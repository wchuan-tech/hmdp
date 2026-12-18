package com.xiangli.modules.ai.chat;

import cn.hutool.core.util.StrUtil;
import com.xiangli.common.context.UserHolder;
import com.xiangli.modules.ai.AiBulkhead;
import com.xiangli.modules.ai.AiErrorCodes;
import com.xiangli.modules.ai.AiException;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.agent.AgentDefinition;
import com.xiangli.modules.ai.agent.AgentLoopFlow;
import com.xiangli.modules.ai.agent.FlowResult;
import com.xiangli.modules.ai.context.HistoryCompactor;
import com.xiangli.modules.ai.dto.ChatLink;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.dto.ChatReply;
import com.xiangli.modules.ai.memory.AiChatMemory;
import com.xiangli.modules.ai.prompt.AiPromptFactory;
import com.xiangli.modules.ai.retrieval.AiRetrievalService;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.service.IShopService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.ai.content.Media;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 对话编排：准备上下文 → 交给单 Agent → 组装回复。
 * <p>
 * <b>L4：不做意图路由。</b>没有「先判断走哪条链」这一步：
 * 空消息给问候、无 Key 给演示、舱壁满给忙碌，其余全部进同一个带工具的 Agent，
 * 由模型自己决定要不要查库（见 {@link AgentLoopFlow}）。
 * <p>
 * {@code prepare()} 仍然保留：关键词检索 + 语义补位 + 提示词上下文 + 预生成 links，
 * 这些是「上下文预加载」，不是分流；删了会让回答质量下降。
 * <p>
 * {@code route} 字段现在是**事后标签**：实际调过工具 → AGENT，否则 SIMPLE，
 * 前端据此决定要不要显示「N 步」角标，语义与改造前一致。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiChatOrchestrator {

    private static final String GREETING = "你好，我是巷里的探店助手。可以问我现在看的这家店值不值得去，"
            + "或者「临桂区评分最高的火锅店是哪家」这种问题，我会去库里查。";

    /** 舱壁满时的回复：明确、可执行，不假装是模型在思考 */
    private static final String BUSY_REPLY = """
            现在问的人有点多，我先歇口气～稍等十几秒再问我，或者直接看看店铺详情里的「AI 点评摘要」。
            """;

    private static final String DEMO_REPLY = """
            我现在是演示模式（服务端没有配置模型 Key），所以只能给你指路：
            · 想看某家店的口碑，打开店铺详情点「AI 点评摘要」
            · 想写探店笔记，在写笔记页点「AI 帮我写」
            服务端设置 XIANGLI_AI_KEY 后重启，我就能正常聊天了。""";

    private static final String ERROR_REPLY = "我这会儿有点忙，稍后再试试？也可以先看看店铺详情里的「AI 点评摘要」。";

    /** mode=plan 的兼容提示：入口还在，但不再走规划流程 */
    static final String DEPRECATED_PLAN_NOTE = "mode=plan 已废弃，统一走 Agent";

    private final AiProperties aiProperties;
    private final IShopService shopService;
    private final AgentLoopFlow agentLoopFlow;
    private final AiBulkhead aiBulkhead;
    private final AiChatMemory aiChatMemory;
    private final AiConversationSupport conversation;
    private final AiRetrievalService retrieval;
    private final AiPromptFactory promptFactory;
    private final AiReplyAssembler assembler;
    private final HistoryCompactor compactor;

    public ChatReply chat(List<ChatMessage> messages, Long shopId, String mode, String rawConversationId) {
        return chat(messages, shopId, mode, rawConversationId, List.of());
    }

    public ChatReply chat(List<ChatMessage> messages, Long shopId, String mode, String rawConversationId,
                          List<Media> media) {
        List<ChatMessage> safe = conversation.sanitize(messages);
        if (safe.isEmpty() || !"user".equals(safe.getLast().role())) {
            return new ChatReply(GREETING, false, List.of(), List.of(), AiRoute.SIMPLE.name(), List.of());
        }

        String latestUser = AiConversationSupport.lastUserText(safe);
        List<String> steps = new ArrayList<>();
        noteDeprecatedMode(mode, steps);

        if (!aiProperties.usable()) {
            return new ChatReply(DEMO_REPLY, true, List.of(), List.of(), AiRoute.SIMPLE.name(), steps);
        }
        if (!aiBulkhead.tryAcquire()) {
            steps.add("舱壁已满（" + aiBulkhead.active() + "/" + aiBulkhead.maxConcurrent() + "），直接降级");
            return new ChatReply(BUSY_REPLY, true, List.of(), List.of(), AiRoute.SIMPLE.name(), steps);
        }

        try {
            return assemble(prepare(safe, shopId, latestUser, rawConversationId, steps), media);
        } catch (Exception e) {
            if (e instanceof AiException ai && (AiErrorCodes.CAPABILITY_TOOLS_UNSUPPORTED.equals(ai.getCode())
                    || AiErrorCodes.CAPABILITY_JSON_UNSUPPORTED.equals(ai.getCode()))) {
                steps.add("降级：" + ai.getMessage() + "（" + ai.getCode() + "）");
            }
            log.warn("AI 对话失败，降级为提示语：{}", e.getMessage());
            return new ChatReply(ERROR_REPLY, true, List.of(), List.of(), AiRoute.SIMPLE.name(), steps);
        } finally {
            aiBulkhead.release();
        }
    }

    /**
     * {@code mode} 已废弃：保留字段只为不破坏外部调用方。
     * <p>
     * 只有 plan 系列值会留一条说明，方便旧演示脚本自证「为什么没有规划过程了」；
     * 其余值静默忽略，不改变任何路径。
     */
    private static void noteDeprecatedMode(String mode, List<String> steps) {
        if (StrUtil.isBlank(mode)) {
            return;
        }
        String normalized = mode.trim().toLowerCase(Locale.ROOT);
        if (normalized.equals("plan") || normalized.equals("plan_execute")
                || normalized.equals("plan-execute") || normalized.equals("planandexecute")) {
            steps.add(DEPRECATED_PLAN_NOTE);
        }
    }

    /** 上下文预加载：历史、当前店铺、检索结果、链接、提示词（不再负责分流） */
    private Prepared prepare(List<ChatMessage> safe, Long shopId, String latestUser,
                             String rawConversationId, List<String> steps) {
        String conversationId = StrUtil.trimToNull(rawConversationId);
        boolean memoryEnabled = conversationId != null && aiProperties.getMemory().isEnabled();
        List<ChatMessage> history = memoryEnabled
                ? conversation.mergeHistory(conversationId, latestUser) : safe;

        Shop current = shopId == null ? null : shopService.getById(shopId);
        AiRetrievalService.Result result = retrieval.retrieve(history, latestUser, shopId);
        List<Shop> related = result.shops();
        String dataContext = promptFactory.buildChatSystem(current, related, result.searched(), result.fallbackNote());
        List<ChatLink> links = new ArrayList<>();
        if (current != null) {
            links.add(assembler.toLink(current));
        }
        assembler.mergeLinks(links, related);

        String system = AgentDefinition.from(aiProperties).systemPrompt(dataContext);
        var compacted = compactor.compact(memoryEnabled ? conversationId : null, system, history);
        if (compacted.droppedTurns() > 0) {
            steps.add((compacted.summarized() ? "摘要：已压缩 " : "历史：已截去 ")
                    + compacted.droppedTurns() * 2 + " 条");
        }
        List<ChatMessage> prompt = compacted.messages();
        return new Prepared(steps, prompt.subList(1, prompt.size()), related, prompt.getFirst().content(), dataContext,
                links, memoryEnabled, conversationId, latestUser);
    }

    /** 唯一的执行体：带工具的 Agent；route 由实际工具调用次数反推 */
    private ChatReply assemble(Prepared p, List<Media> media) {
        var user = UserHolder.getUser();
        Long userId = user == null ? null : user.getId();
        FlowResult flow = media == null || media.isEmpty()
                ? agentLoopFlow.run(p.history(), p.context(), p.dataContext(), null, userId, p.conversationId())
                : agentLoopFlow.run(p.history(), p.context(), p.dataContext(), media, userId, p.conversationId());

        assembler.mergeLinks(p.links(), flow.shops());
        p.steps().addAll(flow.steps());
        List<String> sources = assembler.collectSources(p.related(), flow.shops());
        String route = flow.toolCalls() > 0 ? AiRoute.AGENT.name() : AiRoute.SIMPLE.name();
        return remember(new ChatReply(flow.reply(), false, sources, p.links(), route, p.steps(), flow.metadata()),
                p.memoryEnabled(), p.conversationId(), p.latestUser());
    }

    /**
     * 写入会话记忆。
     * <p>
     * 只有「模型真的答出来了」才写：降级回复（fallback=true）不写，
     * 否则下一轮模型会把「我这会儿有点忙」当成自己说过的话，越聊越乱。
     * 舱壁拒绝、无 Key、异常三条路径在调用本方法前就已 return，天然不落库。
     */
    ChatReply remember(ChatReply reply, boolean memoryEnabled, String conversationId, String latestUser) {
        if (memoryEnabled && reply != null && !reply.fallback()
                && StrUtil.isNotBlank(latestUser) && StrUtil.isNotBlank(reply.reply())) {
            aiChatMemory.addTurn(conversationId, latestUser, reply.reply());
        }
        return reply;
    }

    /** 一次对话准备好的上下文 */
    private record Prepared(List<String> steps, List<ChatMessage> history, List<Shop> related,
                            String context, String dataContext, List<ChatLink> links, boolean memoryEnabled,
                            String conversationId, String latestUser) {
    }
}
