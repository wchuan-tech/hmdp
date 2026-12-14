package com.xiangli.modules.ai.agent;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiException;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.ChatMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 单 Agent 循环（框架 tool calling 驱动）。
 * <p>
 * 这里只做四件事：拼消息、发起一次带工具的调用、取最终回答、组装结果。
 * 「模型要求调工具 → 执行 → 回填 → 再问」由 Spring AI 的 {@code ChatModel} 自己递归完成；
 * 轨迹与次数上限由 {@link TracedToolCallingManager} 在工具执行处挂钩，
 * 具体过程见 {@link AgentTrace}。
 * <p>
 * 和上一版的差别：不再手工解析 JSON、不再维护 for 循环、不再做重复调用拦截——
 * 这些要么由协议本身解决（tool_calls 是结构化的），要么由管理器统一管。
 */
@Slf4j
@Component
public class AgentLoopFlow {

    private static final String SYSTEM_AGENT = """
            你是「巷里」的探店助手，可以调用工具查询本地店铺数据。
            规则：
            - 需要数据时调用工具，一次可以调用一个或多个；不需要工具时直接回答。
            - 最多调用 %d 次工具，超过必须直接给出回答。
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

    /** 测试装配：直接注入回调 */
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
     * 跑一次 Agent 对话。
     *
     * @param history 已清洗的对话历史（最后一条是用户问题）
     * @param context 背景信息（当前店铺 / 预检索结果）
     */
    public FlowResult run(List<ChatMessage> history, String context) {
        int maxToolCalls = Math.max(1, properties.getAgentMaxSteps());
        long budget = properties.getAgentTimeoutMillis() > 0 ? properties.getAgentTimeoutMillis() : 25000L;
        AgentTrace trace = new AgentTrace(maxToolCalls, System.currentTimeMillis() + budget);

        Map<String, Object> toolContext = new HashMap<>();
        toolContext.put(AgentTrace.KEY, trace);
        toolContext.put(AiToolBox.SHOPS_KEY, trace.shops());

        List<Map<String, String>> payload = buildPayload(history, context, maxToolCalls);
        ChatResponse response;
        try {
            response = aiClient.chatWithTools(payload, callbacksSupplier.get(), toolContext);
        } catch (AiException e) {
            String reason = budgetReason(e.getCode());
            if (reason == null) {
                throw e;
            }
            // 上限/超时不是「没查到」：已经查到的结果要交给用户，不能整段丢掉
            log.warn("工具预算耗尽（{}），改用已查到的数据回答", e.getCode());
            trace.addNote("工具预算耗尽，用已查到的数据兜底");
            return new FlowResult(trace.partialAnswer(reason), trace.steps(), trace.shops(), trace.toolCalls());
        }

        String text = response == null || response.getResult() == null
                ? null : response.getResult().getOutput().getText();
        trace.addFinalStep();
        return new FlowResult(resolveReply(text, trace), trace.steps(), trace.shops(), trace.toolCalls());
    }

    /** 把工具预算类错误翻译成给用户看的原因；不是预算问题返回 null（继续上抛） */
    private static String budgetReason(String code) {
        if ("TOOL_LIMIT".equals(code)) {
            return "工具调用次数到上限了";
        }
        if ("TOOL_TIMEOUT".equals(code)) {
            return "查询耗时超出预算";
        }
        return null;
    }

    /** 模型答空时依次回落：最后一轮工具结果首行 → 固定兜底文案 */
    private String resolveReply(String text, AgentTrace trace) {
        String trimmed = StrUtil.trimToNull(text);
        if (trimmed != null) {
            return trimmed;
        }
        String observation = trace.lastObservationLine();
        return StrUtil.blankToDefault(observation, "抱歉，我暂时没能答上来，换个问法再试试？");
    }

    private List<Map<String, String>> buildPayload(List<ChatMessage> history, String context, int maxToolCalls) {
        List<Map<String, String>> payload = new ArrayList<>();
        payload.add(Map.of("role", "system", "content", String.format(SYSTEM_AGENT, maxToolCalls)));
        for (ChatMessage message : history) {
            payload.add(Map.of("role", message.role(), "content", message.content()));
        }
        if (StrUtil.isNotBlank(context)) {
            payload.add(Map.of("role", "user", "content", "【背景】\n" + context));
        }
        return payload;
    }
}
