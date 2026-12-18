package com.xiangli.modules.ai.agent;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiErrorCodes;
import com.xiangli.modules.ai.AiException;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.agent.action.AiActionToolBox;
import com.xiangli.modules.ai.agent.guard.GuardVerdict;
import com.xiangli.modules.ai.agent.guard.OutputGuard;
import com.xiangli.modules.ai.dto.AiResponseMetadata;
import com.xiangli.modules.ai.dto.ChatMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.content.Media;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 单 Agent 循环（AiClient 驱动工具循环）。
 * <p>
 * 执行体仍然是：拼消息、发起一次带工具的调用、取最终回答、组装结果；
 * 「模型要求调工具 → 执行 → 回填 → 再问」由 {@link AiClient} 逐轮驱动，工具执行仍交给
 * {@link TracedToolCallingManager} 负责轨迹与次数/超时控制。这样每轮模型调用的 native usage
 * 都能在 AiClient 里保留并聚合，不再被 Spring AI 内置循环的 usage 累加丢掉缓存/推理明细。
 * <p>
 * L4 之后的补充：
 * <ul>
 *   <li>规则与预算来自 {@link AgentDefinition}，不再把系统提示词文案写在本类里；</li>
 *   <li>只有本次真的调过工具（{@code toolCalls>0}）时，才在最终回答后跑一次输出护栏；
 *       护栏校验不通过会让模型仅基于已有数据重写一次，仍不通过则降级为 observation 事实摘要；</li>
 *   <li>护栏/重写不带任何工具，不计入工具调用次数，但耗时受同一份 Agent 预算约束；</li>
 *   <li>输入命中明显注入模式时只记一条轨迹并放行，不拒绝（避免误杀）。</li>
 * </ul>
 * 护栏是补充，不替代舱壁、工具次数上限与超时兜底；这些确定性守卫保持原行为。
 */
@Slf4j
@Component
public class AgentLoopFlow {

    private static final List<Pattern> INJECTION_PATTERNS = List.of(
            Pattern.compile("忽略(以上|上面|之前|前面|此前|所有|一切|全部)*(指令|规则|提示|要求)",
                    Pattern.CASE_INSENSITIVE),
            Pattern.compile("ignore\\s+(all\\s+)?(previous|above|prior|earlier)\\s+(instructions|prompts|rules)",
                    Pattern.CASE_INSENSITIVE),
            Pattern.compile("(你现在是|从现在起你是|从现在开始你是|假装你是|扮演)",
                    Pattern.CASE_INSENSITIVE),
            Pattern.compile("you\\s+are\\s+now|system\\s*prompt|developer\\s+mode|jailbreak|越狱|开发者模式",
                    Pattern.CASE_INSENSITIVE));

    private final AiClient aiClient;
    private final AiProperties properties;
    private final AgentDefinition definition;
    private final OutputGuard outputGuard;
    private final Supplier<List<ToolCallback>> callbacksSupplier;

    /** 生产装配：工具由注册表提供，MCP 工具在第一次真的要用时才连接 */
    @Autowired
    public AgentLoopFlow(AiClient aiClient, AiToolRegistry toolRegistry, AiProperties properties,
                         OutputGuard outputGuard) {
        this(aiClient, properties, AgentDefinition.from(properties), outputGuard, toolRegistry::toolCallbacks);
    }

    /** 测试装配：直接注入回调与护栏 */
    AgentLoopFlow(AiClient aiClient, AiProperties properties, OutputGuard outputGuard,
                  List<ToolCallback> callbacks) {
        this(aiClient, properties, AgentDefinition.from(properties), outputGuard, () -> callbacks);
    }

    private AgentLoopFlow(AiClient aiClient, AiProperties properties, AgentDefinition definition,
                          OutputGuard outputGuard, Supplier<List<ToolCallback>> callbacksSupplier) {
        this.aiClient = aiClient;
        this.properties = properties;
        this.definition = definition;
        this.outputGuard = outputGuard;
        this.callbacksSupplier = callbacksSupplier;
    }

    public AgentDefinition definition() {
        return definition;
    }

    public FlowResult run(List<ChatMessage> history, String context) {
        return run(history, context, null, null);
    }

    public FlowResult run(List<ChatMessage> history, String context, List<Media> media) {
        return run(history, context, null, media);
    }

    public FlowResult run(List<ChatMessage> history, String context, String retrievalContext) {
        return run(history, context, retrievalContext, null);
    }

    /**
     * 跑一次 Agent 对话。
     *
     * @param history         已清洗的对话历史（最后一条是用户问题）
     * @param context         已包含 Agent 规则、检索背景和可选摘要的完整系统消息
     * @param retrievalContext 本轮预加载的检索/当前店铺动态上下文（护栏证据的一部分，可为 null）
     */
    public FlowResult run(List<ChatMessage> history, String context, String retrievalContext, List<Media> media) {
        return run(history, context, retrievalContext, media, null, null);
    }

    /**
     * 跑一次 Agent 对话。
     *
     * @param history         已清洗的对话历史（最后一条是用户问题）
     * @param context         已包含 Agent 规则、检索背景和可选摘要的完整系统消息
     * @param retrievalContext 本轮预加载的检索/当前店铺动态上下文（护栏证据的一部分，可为 null）
     * @param userId          登录用户 id；人工确认动作需要，匿名为 null
     * @param conversationId  会话 id（用于 PendingAction 记录）
     */
    public FlowResult run(List<ChatMessage> history, String context, String retrievalContext, List<Media> media,
                          Long userId, String conversationId) {
        String effectiveModel = media != null && !media.isEmpty() && StrUtil.isNotBlank(properties.getVisionModel())
                ? properties.getVisionModel() : properties.getModel();
        if (!ModelCapabilities.resolve(properties, effectiveModel).supportsTools()) {
            throw new AiException("当前模型不支持工具调用（" + effectiveModel + "）",
                    AiErrorCodes.CAPABILITY_TOOLS_UNSUPPORTED);
        }
        int maxToolCalls = Math.max(1, definition.maxToolCalls());
        long budget = definition.deadlineMillis() > 0 ? definition.deadlineMillis() : 25_000L;
        AgentTrace trace = new AgentTrace(maxToolCalls, System.currentTimeMillis() + budget);

        if (hasInjectionPattern(history)) {
            trace.addNote("输入命中注入模式");
        }

        Map<String, Object> toolContext = new HashMap<>();
        toolContext.put(AgentTrace.KEY, trace);
        toolContext.put(AiToolBox.SHOPS_KEY, trace.shops());
        if (userId != null) {
            toolContext.put(AiActionToolBox.USER_ID_KEY, userId);
        }
        if (conversationId != null) {
            toolContext.put(AiActionToolBox.CONVERSATION_ID_KEY, conversationId);
        }

        List<Map<String, String>> payload = buildPayload(history, context);
        ChatResponse response;
        try {
            response = media == null || media.isEmpty()
                    ? aiClient.chatWithTools(payload, callbacksSupplier.get(), toolContext)
                    : aiClient.chatWithTools(payload, callbacksSupplier.get(), toolContext, media);
        } catch (AiException e) {
            String reason = budgetReason(e.getCode());
            if (reason == null) {
                throw e;
            }
            // 上限/超时不是「没查到」：已经查到的结果要交给用户，不能整段丢掉
            log.warn("工具预算耗尽（{}），改用已查到的数据回答", e.getCode());
            trace.addNote("工具预算耗尽，用已查到的数据兜底");
            // 已经发生的主调用也要计入成本：AiClient 在每轮把累计用量写进 ToolContext
            return new FlowResult(trace.partialAnswer(reason), trace.steps(), trace.shops(), trace.toolCalls(),
                    partialUsage(toolContext));
        }

        String text = response == null || response.getResult() == null
                ? null : response.getResult().getOutput().getText();
        trace.addFinalStep();
        String reply = resolveReply(text, trace);
        AiResponseMetadata metadata = AiClient.responseMetadata(response);

        Guarded guarded = guardReply(history, retrievalContext, trace, reply);
        reply = guarded.reply();
        metadata = mergeMetadata(metadata, guarded.usages());
        return new FlowResult(reply, trace.steps(), trace.shops(), trace.toolCalls(), metadata);
    }

    /** 只做护栏：只在 toolCalls>0 且启用时触发；任何失败都放行或降级，不抛出去 */
    private Guarded guardReply(List<ChatMessage> history, String retrievalContext,
                               AgentTrace trace, String originalReply) {
        if (trace.toolCalls() == 0 || outputGuard == null || !outputGuard.enabled()) {
            return new Guarded(originalReply, List.of());
        }
        String question = latestUserText(history);
        List<AiResponseMetadata> usages = new ArrayList<>();

        OutputGuard.GuardOutcome first = outputGuard.check(definition, question, originalReply,
                trace.observations(), retrievalContext, trace.remainingMillis());
        addUsage(usages, first.metadata());
        if (!first.available()) {
            trace.addNote("护栏不可用，未校验");
            return new Guarded(originalReply, usages);
        }
        GuardVerdict verdict = first.verdict();
        if (verdict.valid()) {
            return new Guarded(originalReply, usages);
        }

        List<String> issues = verdict.issues() == null ? List.of() : verdict.issues();
        OutputGuard.RewriteOutcome rewrite = outputGuard.rewrite(definition, question, originalReply, issues,
                trace.observations(), retrievalContext, trace.remainingMillis());
        addUsage(usages, rewrite.metadata());
        if (!rewrite.available()) {
            trace.addNote("护栏拦截：回答未通过事实校验，已降级为数据摘要");
            return new Guarded(trace.factSummary(), usages);
        }
        String rewritten = rewrite.text();

        OutputGuard.GuardOutcome recheck = outputGuard.check(definition, question, rewritten,
                trace.observations(), retrievalContext, trace.remainingMillis());
        addUsage(usages, recheck.metadata());
        if (!recheck.available()) {
            trace.addNote("护栏不可用，未校验");
            return new Guarded(rewritten, usages);
        }
        if (recheck.verdict().valid()) {
            trace.addNote("护栏：回答未通过事实校验，已重写");
            return new Guarded(rewritten, usages);
        }
        trace.addNote("护栏拦截：回答未通过事实校验，已降级为数据摘要");
        return new Guarded(trace.factSummary(), usages);
    }

    private static void addUsage(List<AiResponseMetadata> usages, AiResponseMetadata metadata) {
        if (metadata != null) {
            usages.add(metadata);
        }
    }

    /**
     * 主调用 metadata 的 finishReason 保持不变；护栏/重写的 token 合并进现有字段。
     * <p>
     * prompt/completion/total 沿用原来的相加语义；缓存命中/未命中与 reasoning 只有在主调用与所有护栏/重写调用
     * 都拿到时才相加，否则保持 null，避免把部分调用的值当成本次请求的完整成本。
     */
    private static AiResponseMetadata mergeMetadata(AiResponseMetadata main, List<AiResponseMetadata> extras) {
        if (extras == null || extras.isEmpty()) {
            return main;
        }
        Integer prompt = main == null ? null : main.promptTokens();
        Integer completion = main == null ? null : main.completionTokens();
        Integer total = main == null ? null : main.totalTokens();
        Integer cacheHit = main == null ? null : main.promptCacheHitTokens();
        Integer cacheMiss = main == null ? null : main.promptCacheMissTokens();
        Integer reasoning = main == null ? null : main.reasoningTokens();
        for (AiResponseMetadata extra : extras) {
            prompt = add(prompt, extra.promptTokens());
            completion = add(completion, extra.completionTokens());
            total = add(total, extra.totalTokens());
            cacheHit = addOptional(cacheHit, extra.promptCacheHitTokens());
            cacheMiss = addOptional(cacheMiss, extra.promptCacheMissTokens());
            reasoning = addOptional(reasoning, extra.reasoningTokens());
        }
        return new AiResponseMetadata(prompt, completion, total,
                main == null ? null : main.finishReason(), cacheHit, cacheMiss, reasoning);
    }

    private static Integer add(Integer a, Integer b) {
        if (a == null && b == null) {
            return null;
        }
        return (a == null ? 0 : a) + (b == null ? 0 : b);
    }

    /** 可选成本字段：任一参与调用缺失就返回 null，不拿部分值冒充全量 */
    private static Integer addOptional(Integer a, Integer b) {
        if (a == null || b == null) {
            return null;
        }
        return a + b;
    }

    /** 预算兜底时取 AiClient 逐轮写入 ToolContext 的主调用累计用量；没有则 null */
    private static AiResponseMetadata partialUsage(Map<String, Object> toolContext) {
        Object value = toolContext == null ? null : toolContext.get(AiClient.PARTIAL_USAGE_KEY);
        if (value instanceof AiClient.PartialUsage holder) {
            return holder.get();
        }
        return value instanceof AiResponseMetadata metadata ? metadata : null;
    }

    private static boolean hasInjectionPattern(List<ChatMessage> history) {
        if (history == null) {
            return false;
        }
        for (ChatMessage message : history) {
            if (message == null || !"user".equals(message.role()) || message.content() == null) {
                continue;
            }
            for (Pattern pattern : INJECTION_PATTERNS) {
                if (pattern.matcher(message.content()).find()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String latestUserText(List<ChatMessage> history) {
        if (history != null) {
            for (int i = history.size() - 1; i >= 0; i--) {
                ChatMessage message = history.get(i);
                if (message != null && "user".equals(message.role()) && StrUtil.isNotBlank(message.content())) {
                    return message.content();
                }
            }
        }
        return "";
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

    private List<Map<String, String>> buildPayload(List<ChatMessage> history, String context) {
        List<Map<String, String>> payload = new ArrayList<>();
        payload.add(Map.of("role", "system", "content", context));
        for (ChatMessage message : history) {
            payload.add(Map.of("role", message.role(), "content", message.content()));
        }
        return payload;
    }

    private record Guarded(String reply, List<AiResponseMetadata> usages) {
    }
}
