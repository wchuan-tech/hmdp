package com.xiangli.modules.ai.agent;

import com.xiangli.modules.ai.AiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 给 Agent 的工具循环加两个钩子：记录轨迹、限制次数。
 * <p>
 * 工具循环现在由 {@code AiClient} 逐轮驱动（{@code internalToolExecutionEnabled(false)}），
 * 每轮模型响应后调用本 manager 的 {@code executeToolCalls} 执行工具、回填消息，再进入下一轮模型调用；
 * 本 manager 仍然只装饰工具执行这一步，不驱动模型也不保存每轮 usage：
 * <ul>
 *   <li><b>钩子 A</b>：每次工具执行后按「第 N 次工具调用：name(args) → 结果」写进 {@link AgentTrace}，
 *       同时店铺由工具自己经 ToolContext 塞进 trace（这里不碰）；</li>
 *   <li><b>钩子 B</b>：达到 {@code agentMaxSteps} 后不再真正执行工具，而是回填一句终止指令，
 *       只给模型一轮机会；再要工具就抛 {@code TOOL_LIMIT}，由上层降级。</li>
 * </ul>
 * 为什么不用「返回 returnDirect 直接收尾」：那样最终回答会变成工具输出，而不是模型的话。
 * <p>
 * 状态全部从 {@code ToolCallingChatOptions.getToolContext()} 里取，**没有实例字段存请求数据**，
 * 所以这个 manager 是单例也安全。
 */
@Slf4j
public class TracedToolCallingManager implements ToolCallingManager {

    /** 超限时回填给模型的工具结果内容 */
    static final String TERMINAL_TEXT = "已达工具调用上限，不要再调用任何工具，直接给出最终回答。";

    private final ToolCallingManager delegate;

    public TracedToolCallingManager(ToolCallingManager delegate) {
        this.delegate = delegate;
    }

    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
        return delegate.resolveToolDefinitions(options);
    }

    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response) {
        AgentTrace trace = traceOf(prompt);
        if (trace == null) {
            // 不是 Agent 链路（没有带 trace 的调用）：原样交给框架
            return delegate.executeToolCalls(prompt, response);
        }
        if (trace.expired()) {
            throw new AiException("工具调用超出耗时预算", "TOOL_TIMEOUT");
        }
        if (trace.overLimit()) {
            if (trace.terminalRounds() >= 1) {
                throw new AiException("工具调用次数超过上限", "TOOL_LIMIT");
            }
            trace.enterTerminalRound();
            log.warn("Agent 工具调用已达上限，注入终止指令（不再执行工具）");
            return terminalResult(prompt, response);
        }

        ToolExecutionResult result;
        try {
            result = delegate.executeToolCalls(prompt, response);
        } catch (Exception e) {
            // 兜底：@Tool 方法走 MethodToolCallback 时框架会自己转成错误文本，
            // 但自定义 ToolCallback（例如 MCP 之外的实现）可能直接抛出来，
            // 这里再兜一层，保证异常不会穿透成 500
            log.warn("工具执行异常，转为错误结果继续：{}", e.getMessage());
            String message = "工具执行失败：" + e.getMessage();
            for (AssistantMessage.ToolCall call : response.getResult().getOutput().getToolCalls()) {
                trace.record(call.name(), call.arguments(), message);
            }
            return toolErrorResult(prompt, response, message);
        }
        recordExecutedCalls(trace, response, result);
        return result;
    }

    /** 从 prompt 的 options 里取本次请求的 trace；取不到说明不是 Agent 调用 */
    private static AgentTrace traceOf(Prompt prompt) {
        if (prompt == null || !(prompt.getOptions() instanceof ToolCallingChatOptions options)) {
            return null;
        }
        Map<String, Object> context = options.getToolContext();
        if (context == null) {
            return null;
        }
        Object value = context.get(AgentTrace.KEY);
        return value instanceof AgentTrace trace ? trace : null;
    }

    /**
     * 只记录「本次响应要求的那几个工具」的结果。
     * <p>
     * 不能遍历整段历史：{@code conversationHistory()} 里还带着前几轮的工具结果，
     * 每轮都扫一遍会把同一次调用重复记很多次。
     */
    private void recordExecutedCalls(AgentTrace trace, ChatResponse response, ToolExecutionResult result) {
        AssistantMessage output = response.getResult() == null ? null : response.getResult().getOutput();
        if (output == null || !output.hasToolCalls()) {
            return;
        }
        Map<String, String> argsById = new HashMap<>();
        for (AssistantMessage.ToolCall call : output.getToolCalls()) {
            argsById.put(call.id(), call.arguments());
        }
        for (Message message : result.conversationHistory()) {
            if (!(message instanceof ToolResponseMessage toolMessage)) {
                continue;
            }
            for (ToolResponseMessage.ToolResponse toolResponse : toolMessage.getResponses()) {
                String args = argsById.get(toolResponse.id());
                if (args != null) {
                    trace.record(toolResponse.name(), args, toolResponse.responseData());
                }
            }
        }
    }

    /** 工具执行抛异常时的兜底：按协议回填错误文本，让模型自己决定怎么往下说 */
    private ToolExecutionResult toolErrorResult(Prompt prompt, ChatResponse response, String message) {
        return buildToolResponseResult(prompt, response, message);
    }

    /**
     * 超限时不再执行工具，直接按协议回填每个 tool_call 的响应。
     * <p>
     * 必须逐个回填：assistant 消息里声明了 N 个 tool_calls，就要求有 N 个 role=tool 的响应，
     * 少一个模型会报协议错误。
     */
    private ToolExecutionResult terminalResult(Prompt prompt, ChatResponse response) {
        return buildToolResponseResult(prompt, response, TERMINAL_TEXT);
    }

    /** 按 assistant 声明的 tool_calls 逐个回填内容，保证协议完整 */
    private ToolExecutionResult buildToolResponseResult(Prompt prompt, ChatResponse response, String content) {
        AssistantMessage output = response.getResult().getOutput();
        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
        for (AssistantMessage.ToolCall call : output.getToolCalls()) {
            responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), content));
        }
        List<Message> history = new ArrayList<>(prompt.getInstructions());
        history.add(output);
        history.add(ToolResponseMessage.builder().responses(responses).build());

        List<Message> immutable = List.copyOf(history);
        return new ToolExecutionResult() {
            @Override
            public List<Message> conversationHistory() {
                return immutable;
            }
        };
    }
}
