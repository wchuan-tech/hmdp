package com.xiangli.modules.ai.agent;

import com.xiangli.modules.ai.AiException;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TracedToolCallingManager} 的钩子测试。
 * <p>
 * 用真实的 {@code DefaultToolCallingManager} 作委托 + 可控的 {@link ToolCallback}，
 * 覆盖：轨迹记录、次数上限注入终止指令、再超限抛受控异常、工具异常转文本、请求级隔离。
 */
class TracedToolCallingManagerTest {

    @Test
    @DisplayName("记录一次工具执行：轨迹一条，工具结果回填进历史")
    void records_tool_execution() {
        AgentTrace trace = newTrace(4);
        TracedToolCallingManager manager = manager(args -> "查到 2 家店");

        ToolExecutionResult result = manager.executeToolCalls(prompt(trace), toolCallResponse("searchShop"));

        assertEquals(1, trace.steps().size());
        assertTrue(trace.steps().get(0).contains("searchShop"));
        assertTrue(trace.steps().get(0).contains("查到 2 家店"));
        Message last = result.conversationHistory().get(result.conversationHistory().size() - 1);
        assertTrue(last instanceof ToolResponseMessage);
        assertEquals("查到 2 家店", ((ToolResponseMessage) last).getResponses().get(0).responseData());
    }

    @Test
    @DisplayName("工具抛异常：由框架转成错误文本，不向外抛")
    void tool_exception_becomes_text() {
        AgentTrace trace = newTrace(4);
        ToolCallback broken = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name("searchShop").description("d").inputSchema("{}").build();
            }

            @Override
            public String call(String arguments) {
                throw new IllegalStateException("数据库挂了");
            }
        };
        TracedToolCallingManager manager = manager(broken, 1);

        ToolExecutionResult result = manager.executeToolCalls(prompt(trace), toolCallResponse("searchShop"));

        String data = ((ToolResponseMessage) result.conversationHistory()
                .get(result.conversationHistory().size() - 1)).getResponses().get(0).responseData();
        assertFalse(data.isBlank());
        assertTrue(data.toLowerCase().contains("error") || data.contains("失败"), "应为错误文本：" + data);
        assertEquals(1, trace.steps().size());
    }

    @Test
    @DisplayName("超过上限：不再执行工具，回填终止指令")
    void over_limit_injects_terminal_instruction() {
        AgentTrace trace = newTrace(1);
        AtomicInteger executions = new AtomicInteger();
        TracedToolCallingManager manager = manager(args -> {
            executions.incrementAndGet();
            return "查到 1 家店";
        });

        manager.executeToolCalls(prompt(trace), toolCallResponse("searchShop"));
        ToolExecutionResult terminal = manager.executeToolCalls(prompt(trace), toolCallResponse("searchShop"));

        assertEquals(1, executions.get(), "第二次不应再执行工具");
        Message last = terminal.conversationHistory().get(terminal.conversationHistory().size() - 1);
        String data = ((ToolResponseMessage) last).getResponses().get(0).responseData();
        assertEquals(TracedToolCallingManager.TERMINAL_TEXT, data);
    }

    @Test
    @DisplayName("终止指令给过一轮后仍要工具：抛 TOOL_LIMIT")
    void second_over_limit_throws() {
        AgentTrace trace = newTrace(1);
        TracedToolCallingManager manager = manager(args -> "查到 1 家店");

        manager.executeToolCalls(prompt(trace), toolCallResponse("searchShop"));
        manager.executeToolCalls(prompt(trace), toolCallResponse("searchShop"));

        AiException error = assertThrows(AiException.class,
                () -> manager.executeToolCalls(prompt(trace), toolCallResponse("searchShop")));
        assertEquals("TOOL_LIMIT", error.getCode());
    }

    @Test
    @DisplayName("超出耗时预算：抛 TOOL_TIMEOUT")
    void expired_trace_throws() {
        AgentTrace trace = new AgentTrace(4, System.currentTimeMillis() - 1);
        TracedToolCallingManager manager = manager(args -> "结果");

        AiException error = assertThrows(AiException.class,
                () -> manager.executeToolCalls(prompt(trace), toolCallResponse("searchShop")));
        assertEquals("TOOL_TIMEOUT", error.getCode());
    }

    @Test
    @DisplayName("没有 trace 的调用：原样透传，不影响其它链路")
    void without_trace_delegates_directly() {
        TracedToolCallingManager manager = manager(args -> "结果");
        Prompt plain = new Prompt(List.of(new UserMessage("你好")));

        ToolExecutionResult result = manager.executeToolCalls(plain, toolCallResponse("searchShop"));

        assertFalse(result.conversationHistory().isEmpty());
    }

    // ---------------------------------------------------------------- 辅助

    private static AgentTrace newTrace(int maxCalls) {
        return new AgentTrace(maxCalls, System.currentTimeMillis() + 60_000);
    }

    private static Prompt prompt(AgentTrace trace) {
        return new Prompt(List.of(new UserMessage("推荐几家火锅店")),
                ToolCallingChatOptions.builder()
                        .toolContext(Map.of(AgentTrace.KEY, trace))
                        .build());
    }

    private static ChatResponse toolCallResponse(String toolName) {
        AssistantMessage message = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", toolName, "{\"keyword\":\"火锅\"}")))
                .build();
        return ChatResponse.builder().generations(List.of(new Generation(message))).build();
    }

    /** 用真实默认实现做委托，工具行为由 fake 提供 */
    private static TracedToolCallingManager manager(java.util.function.Function<String, String> fake) {
        ToolCallback callback = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name("searchShop").description("d").inputSchema("{}").build();
            }

            @Override
            public String call(String arguments) {
                return fake.apply(arguments);
            }
        };
        return manager(callback, 1);
    }

    private static TracedToolCallingManager manager(ToolCallback callback, int ignored) {
        ToolCallbackResolver resolver = name -> callback;
        ToolCallingManager delegate = ToolCallingManager.builder()
                .observationRegistry(ObservationRegistry.NOOP)
                .toolCallbackResolver(resolver)
                .toolExecutionExceptionProcessor(new DefaultToolExecutionExceptionProcessor(false))
                .build();
        return new TracedToolCallingManager(delegate);
    }
}
