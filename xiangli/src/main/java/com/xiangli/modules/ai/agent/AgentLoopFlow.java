package com.xiangli.modules.ai.agent;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.shop.entity.Shop;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 单 Agent 循环（ReAct 风格，原生 function calling）。
 * <p>
 * 和最初的「让模型输出 JSON、再正则抠」相比，这里改成 OpenAI 风格的 tool calling：
 * 工具 schema 由框架从 {@code @Tool} 注解生成，模型直接返回 {@code tool_calls}，
 * 不再需要文本协议和格式纠正——模型跑偏的概率先降了一大截。
 * <p>
 * 但工具执行仍然由本类手工驱动（{@code internalToolExecutionEnabled(false)}），原因：
 * <ul>
 *   <li>{@code steps} 轨迹要展示每一步调用了什么、结果如何；</li>
 *   <li>总耗时预算、最大步数、重复调用拦截都依赖在每轮之间做判断；</li>
 *   <li>工具结果要截断后再回填，避免一次查询把上下文撑爆。</li>
 * </ul>
 * 用「assistant 文本」承载 thought 语义：模型常见的输出是「先说一句理由，再给 tool_calls」，
 * 这句文本会写进过程记录，下一轮模型看得到自己刚才在想什么。
 */
@Slf4j
@Component
public class AgentLoopFlow {

    private static final String SYSTEM_AGENT = """
            你是「巷里」的探店助手，可以调用工具查询本地店铺数据。
            规则：
            - 需要数据时调用工具，一次可以调用一个或多个；不需要工具时直接回答。
            - 最多调用 %d 次工具，超过后必须直接给出回答。
            - 只能使用工具返回的数据，严禁编造店名、评分、地址、营业时间。
            - 回答里提到具体店铺时写全名，前端会把它渲染成可点击链接。
            - 不要用相同参数重复调用同一个工具；信息够了就直接回答。
            """;

    private final AiClient aiClient;
    private final AiProperties properties;
    private final Supplier<List<ToolCallback>> callbacksSupplier;

    /** 生产装配：工具由注册表提供，MCP 工具在第一次真的要用时才连接 */
    @Autowired
    public AgentLoopFlow(AiClient aiClient, AiToolRegistry toolRegistry, AiProperties properties) {
        this(aiClient, properties, toolRegistry::toolCallbacks);
    }

    /** 测试装配：直接注入回调，便于伪造工具行为 */
    AgentLoopFlow(AiClient aiClient, AiProperties properties, List<ToolCallback> callbacks) {
        this(aiClient, properties, () -> callbacks);
    }

    private AgentLoopFlow(AiClient aiClient, AiProperties properties,
                          Supplier<List<ToolCallback>> callbacksSupplier) {
        this.aiClient = aiClient;
        this.properties = properties;
        this.callbacksSupplier = callbacksSupplier;
    }

    /**
     * 跑一轮 Agent 循环。
     *
     * @param history 已清洗的对话历史（最后一条是用户问题）
     * @param context 背景信息（当前店铺 / 预检索结果）
     */
    public FlowResult run(List<ChatMessage> history, String context) {
        int maxSteps = Math.max(1, properties.getAgentMaxSteps());
        long budget = properties.getAgentTimeoutMillis() > 0 ? properties.getAgentTimeoutMillis() : 25000L;
        long deadline = System.currentTimeMillis() + budget;

        // 每次对话解析一次工具列表：MCP 可能刚连上，也可能刚掉线
        List<ToolCallback> toolCallbacks = callbacksSupplier.get();
        Map<String, ToolCallback> callbacksByName = new HashMap<>();
        for (ToolCallback callback : toolCallbacks) {
            callbacksByName.put(callback.getToolDefinition().name(), callback);
        }

        List<String> steps = new ArrayList<>();
        List<Shop> touched = new ArrayList<>();
        StringBuilder trace = new StringBuilder();
        String lastSignature = null;
        String lastObservation = null;

        for (int round = 0; round < maxSteps; round++) {
            if (System.currentTimeMillis() > deadline) {
                steps.add("达到耗时预算，提前收尾");
                break;
            }

            ChatResponse response = callModel(history, context, trace, touched, toolCallbacks);
            if (response == null || response.getResult() == null) {
                // 模型偶尔会返回空响应（超时、被截断）；不抛异常，带着已有观察收尾
                steps.add("第 " + (round + 1) + " 轮：模型返回为空，提前收尾");
                break;
            }
            AssistantMessage output = response.getResult().getOutput();
            String text = StrUtil.trimToNull(output.getText());
            List<AssistantMessage.ToolCall> toolCalls = output.getToolCalls();

            if (toolCalls == null || toolCalls.isEmpty()) {
                // 最终回答本身就是 text，不再重复塞进轨迹
                steps.add("第 " + (round + 1) + " 轮：模型给出最终回答");
                return new FlowResult(StrUtil.blankToDefault(text, fallback(lastObservation)), steps, touched);
            }

            boolean unknownTool = false;
            for (AssistantMessage.ToolCall toolCall : toolCalls) {
                ToolCallback callback = callbacksByName.get(toolCall.name());
                if (callback == null) {
                    // 模型调了不存在的工具：记一笔就收尾，重试只会浪费预算
                    steps.add("第 " + (round + 1) + " 轮：未知工具 " + toolCall.name() + "，结束循环");
                    trace.append("\n【未知工具】").append(toolCall.name()).append("，本次未执行。\n");
                    unknownTool = true;
                    continue;
                }
                String signature = toolCall.name() + "|" + toolCall.arguments();
                if (signature.equals(lastSignature)) {
                    steps.add("第 " + (round + 1) + " 轮：重复调用 " + toolCall.name() + "，已跳过");
                    trace.append("\n【重复调用】").append(toolCall.name())
                            .append(" 参数与上次相同，已跳过，避免浪费调用预算。\n");
                    continue;
                }

                String observation;
                try {
                    observation = callback.call(toolCall.arguments(), new ToolContext(toolContext(touched)));
                } catch (Exception e) {
                    observation = "工具 " + toolCall.name() + " 执行失败：" + e.getMessage();
                    log.warn("工具 {} 执行异常：{}", toolCall.name(), e.getMessage());
                }

                lastSignature = signature;
                lastObservation = observation;
                steps.add("第 " + (round + 1) + " 轮：调用 " + toolCall.name()
                        + describeArgs(toolCall.arguments()) + noteSuffix(text) + " → " + oneLine(observation));
                trace.append("\n【工具调用：").append(toolCall.name()).append("】参数：")
                        .append(oneLine(toolCall.arguments()))
                        .append("\n结果：").append(observation).append("\n");
            }

            if (unknownTool) {
                return new FlowResult(StrUtil.blankToDefault(text, fallback(lastObservation)), steps, touched);
            }
            if (text != null) {
                // 模型这一轮的说明（thought）：放进过程记录，下一轮能看到自己刚想过什么
                trace.append("\n【模型说明】").append(text).append("\n");
            }
        }

        // 步数或时间用尽：不再给工具，让模型基于已有观察直接总结
        String summary = aiClient.chatMessages(buildPayload(history, context, trace,
                "已达工具调用上限，请基于以上结果直接给出最终回答，不要再调用工具。"));
        steps.add("达到步数上限，强制汇总");
        return new FlowResult(StrUtil.blankToDefault(StrUtil.trimToNull(summary), fallback(lastObservation)),
                steps, touched);
    }

    private ChatResponse callModel(List<ChatMessage> history, String context,
                                   StringBuilder trace, List<Shop> touched,
                                   List<ToolCallback> toolCallbacks) {
        List<Map<String, String>> payload = new ArrayList<>();
        payload.add(Map.of("role", "system", "content",
                String.format(SYSTEM_AGENT, Math.max(1, properties.getAgentMaxSteps()))));
        for (ChatMessage message : history) {
            payload.add(Map.of("role", message.role(), "content", message.content()));
        }
        StringBuilder user = new StringBuilder();
        if (StrUtil.isNotBlank(context)) {
            user.append("【背景】\n").append(context).append("\n");
        }
        if (trace.length() > 0) {
            user.append("【过程记录】").append(trace)
                    .append("\n请继续：需要数据就调用工具，信息够了就直接回答。\n");
        }
        if (user.length() > 0) {
            payload.add(Map.of("role", "user", "content", user.toString()));
        }
        return aiClient.chatWithTools(payload, toolCallbacks, toolContext(touched));
    }

    private List<Map<String, String>> buildPayload(List<ChatMessage> history, String context,
                                                   StringBuilder trace, String instruction) {
        List<Map<String, String>> payload = new ArrayList<>();
        payload.add(Map.of("role", "system", "content",
                "你是「巷里」的探店助手。请基于给定的工具查询结果回答用户，不要编造数据。"));
        for (ChatMessage message : history) {
            payload.add(Map.of("role", message.role(), "content", message.content()));
        }
        StringBuilder user = new StringBuilder();
        if (StrUtil.isNotBlank(context)) {
            user.append("【背景】\n").append(context).append("\n");
        }
        user.append("【工具查询结果】").append(trace).append("\n").append(instruction);
        payload.add(Map.of("role", "user", "content", user.toString()));
        return payload;
    }

    private static Map<String, Object> toolContext(List<Shop> touched) {
        return Map.of(AiToolBox.SHOPS_KEY, touched);
    }

    private static String noteSuffix(String text) {
        return StrUtil.isBlank(text) ? "" : "（模型说明：" + oneLine(text) + "）";
    }

    private static String describeArgs(String args) {
        return StrUtil.isBlank(args) || "{}".equals(args.trim()) ? "" : "(" + oneLine(args) + ")";
    }

    private static String fallback(String observation) {
        String line = firstLine(observation);
        return StrUtil.blankToDefault(line, "抱歉，我暂时没能答上来，换个问法再试试？");
    }

    private static String firstLine(String text) {
        if (StrUtil.isBlank(text)) {
            return null;
        }
        for (String line : text.split("\\R")) {
            if (StrUtil.isNotBlank(line)) {
                return oneLine(line.trim());
            }
        }
        return null;
    }

    private static String oneLine(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() > 80 ? flat.substring(0, 80) + "…" : flat;
    }
}
