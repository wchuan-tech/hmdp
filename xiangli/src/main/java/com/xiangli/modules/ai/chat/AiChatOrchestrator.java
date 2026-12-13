package com.xiangli.modules.ai.chat;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.ai.AiBulkhead;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.agent.AgentLoopFlow;
import com.xiangli.modules.ai.agent.FlowResult;
import com.xiangli.modules.ai.agent.PlanExecuteFlow;
import com.xiangli.modules.ai.dto.ChatLink;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.dto.ChatReply;
import com.xiangli.modules.ai.memory.AiChatMemory;
import com.xiangli.modules.ai.prompt.AiPromptFactory;
import com.xiangli.modules.ai.retrieval.AiRetrievalService;
import com.xiangli.modules.ai.router.AiIntentRouter;
import com.xiangli.modules.ai.router.AiRoute;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.service.IShopService;
import jakarta.annotation.Resource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 对话编排：准备上下文 → 选路 → 执行 → 组装回复。
 * <p>
 * 从 {@code AiServiceImpl.chat} 拆出来，四段各自一个方法，主流程 ≤40 行。
 * 行为与拆分前逐条对齐：空输入问候、无 Key 演示、舱壁快速失败、异常降级、
 * 只在成功时写记忆。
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

    private final AiProperties aiProperties;
    private final AiClient aiClient;
    private final IShopService shopService;
    private final AiIntentRouter intentRouter;
    private final AgentLoopFlow agentLoopFlow;
    private final PlanExecuteFlow planExecuteFlow;
    private final AiBulkhead aiBulkhead;
    private final AiChatMemory aiChatMemory;
    private final AiConversationSupport conversation;
    private final AiRetrievalService retrieval;
    private final AiPromptFactory promptFactory;
    private final AiReplyAssembler assembler;

    public ChatReply chat(List<ChatMessage> messages, Long shopId, String mode, String rawConversationId) {
        List<ChatMessage> safe = conversation.sanitize(messages);
        if (safe.isEmpty()) {
            return new ChatReply(GREETING, false, List.of(), List.of(), AiRoute.SIMPLE.name(), List.of());
        }

        String latestUser = AiConversationSupport.lastUserText(safe);
        AiIntentRouter.Decision decision = intentRouter.decide(latestUser, mode);
        List<String> steps = new ArrayList<>();
        steps.add("路由：" + decision.route().label() + "（" + decision.reason() + "）");

        if (!aiProperties.usable()) {
            return new ChatReply(DEMO_REPLY, true, List.of(), List.of(), decision.route().name(), steps);
        }
        if (!aiBulkhead.tryAcquire()) {
            steps.add("舱壁已满（" + aiBulkhead.active() + "/" + aiBulkhead.maxConcurrent() + "），直接降级");
            return new ChatReply(BUSY_REPLY, true, List.of(), List.of(), decision.route().name(), steps);
        }

        try {
            Prepared prepared = prepare(safe, shopId, decision, latestUser, rawConversationId, steps);
            return assemble(prepared);
        } catch (Exception e) {
            log.warn("AI 对话失败，降级为提示语：{}", e.getMessage());
            return new ChatReply(ERROR_REPLY, true, List.of(), List.of(), decision.route().name(), steps);
        } finally {
            aiBulkhead.release();
        }
    }

    /** 准备历史、当前店铺、检索结果、链接与上下文 */
    private Prepared prepare(List<ChatMessage> safe, Long shopId, AiIntentRouter.Decision decision,
                             String latestUser, String rawConversationId, List<String> steps) {
        String conversationId = StrUtil.trimToNull(rawConversationId);
        boolean memoryEnabled = conversationId != null && aiProperties.getMemory().isEnabled();
        List<ChatMessage> history = memoryEnabled
                ? conversation.mergeHistory(conversationId, latestUser) : safe;

        Shop current = shopId == null ? null : shopService.getById(shopId);
        AiRetrievalService.Extracted extracted = retrieval.extract(history);
        boolean searched = shopId == null && (extracted.area() != null || extracted.keyword() != null);
        List<Shop> related = searched
                ? retrieval.searchShops(extracted.area(), extracted.keyword()) : List.of();

        String fallbackNote = null;
        if (searched && related.isEmpty() && extracted.keyword() != null) {
            List<Shop> fallback = retrieval.fallbackByGenre(extracted.area(), extracted.keyword());
            if (!fallback.isEmpty()) {
                related = fallback;
                fallbackNote = retrieval.fallbackNote(extracted.keyword(), fallback);
            }
        }

        // 语义补位：关键词命中不足 3 家时才走向量，省一次 embedding 调用
        related = retrieval.mergeSemantic(related, latestUser, shopId == null);

        String context = promptFactory.buildChatSystem(current, related, searched, fallbackNote);
        List<ChatLink> links = new ArrayList<>();
        if (current != null) {
            links.add(assembler.toLink(current));
        }
        assembler.mergeLinks(links, related);

        return new Prepared(decision, steps, history, related, context, links,
                memoryEnabled, conversationId, latestUser);
    }

    /** 按路由执行，并组装最终回复（含写记忆） */
    private ChatReply assemble(Prepared p) {
        FlowResult flow = switch (p.decision().route()) {
            case AGENT -> agentLoopFlow.run(p.history(), p.context());
            case PLAN_EXECUTE -> planExecuteFlow.run(p.history(), p.context());
            case SIMPLE -> null;
        };

        if (flow == null) {
            if (p.decision().route() != AiRoute.SIMPLE) {
                p.steps().add("复杂流程没有产出结果，退回简单回答");
            }
            return remember(simpleReply(p), p.memoryEnabled(), p.conversationId(), p.latestUser());
        }

        assembler.mergeLinks(p.links(), flow.shops());
        p.steps().addAll(flow.steps());
        List<String> sources = assembler.collectSources(p.related(), flow.shops());
        return remember(new ChatReply(flow.reply(), false, sources, p.links(),
                p.decision().route().name(), p.steps()),
                p.memoryEnabled(), p.conversationId(), p.latestUser());
    }

    /** 简单流程：一次调用直接回答 */
    private ChatReply simpleReply(Prepared p) {
        List<Map<String, String>> payload = new ArrayList<>(p.history().size() + 1);
        payload.add(Map.of("role", "system", "content", p.context()));
        for (ChatMessage message : p.history()) {
            payload.add(Map.of("role", message.role(), "content", message.content()));
        }
        String reply = aiClient.chatMessages(payload).trim();
        List<String> sources = p.related().stream().map(Shop::getName).collect(Collectors.toList());
        return new ChatReply(reply, false, sources, p.links(), p.decision().route().name(), p.steps());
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
    private record Prepared(AiIntentRouter.Decision decision, List<String> steps,
                            List<ChatMessage> history, List<Shop> related, String context,
                            List<ChatLink> links, boolean memoryEnabled, String conversationId,
                            String latestUser) {
    }
}
