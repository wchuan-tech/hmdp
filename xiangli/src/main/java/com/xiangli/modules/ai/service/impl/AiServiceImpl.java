package com.xiangli.modules.ai.service.impl;

import com.xiangli.common.result.Result;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.chat.AiChatOrchestrator;
import com.xiangli.modules.ai.chat.AiConversationSupport;
import com.xiangli.modules.ai.draft.AiDraftService;
import com.xiangli.modules.ai.dto.BlogDraft;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.dto.ChatRequest;
import com.xiangli.modules.ai.dto.ChatReply;
import com.xiangli.modules.ai.dto.ShopAiSummary;
import com.xiangli.modules.ai.service.IAiService;
import com.xiangli.modules.ai.summary.AiSummaryService;
import com.xiangli.modules.ai.multimodal.AiImageAttachmentService;
import com.xiangli.common.context.UserHolder;
import org.springframework.ai.content.Media;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * AI 能力的门面实现。
 * <p>
 * 只做委托，不放业务逻辑：对话编排在 {@link AiChatOrchestrator}，
 * 草稿在 {@link AiDraftService}，摘要在 {@link AiSummaryService}。
 * 对外的 {@link IAiService} 契约与返回结构完全不变。
 */
@Service
@RequiredArgsConstructor
public class AiServiceImpl implements IAiService {

    private final AiProperties aiProperties;
    private final AiChatOrchestrator chatOrchestrator;
    private final AiConversationSupport conversation;
    private final AiDraftService draftService;
    private final AiSummaryService summaryService;
    private final AiImageAttachmentService imageAttachments;

    @Override
    public Result chat(ChatRequest req) {
        int limit = aiProperties.getContext().getMaxHistoryMessages();
        if (req.messages() != null && req.messages().size() > limit) {
            return Result.fail("最多带 " + limit + " 条消息（含当前问题）");
        }
        try {
            List<Media> media = imageAttachments.resolve(req.imageUrls(), UserHolder.getUser());
            return Result.ok(chat(req.messages(), req.shopId(), req.mode(), req.conversationId(), media));
        } catch (IllegalArgumentException e) {
            return Result.fail(e.getMessage());
        }
    }

    @Override
    public ChatReply chat(List<ChatMessage> messages, Long shopId, String mode, String conversationId) {
        return chatOrchestrator.chat(messages, shopId, mode, conversationId, List.of());
    }

    @Override
    public ChatReply chat(List<ChatMessage> messages, Long shopId, String mode, String conversationId, List<Media> media) {
        return chatOrchestrator.chat(messages, shopId, mode, scopedConversation(conversationId), media);
    }

    @Override
    public void clearConversation(String conversationId) {
        String scoped = scopedConversation(conversationId);
        if (scoped != null) conversation.clear(scoped);
    }

    @Override
    public BlogDraft draftBlog(Long shopId, String keywords, String style) {
        return draftService.draftBlog(shopId, keywords, style);
    }

    @Override
    public ShopAiSummary summarizeShop(Long shopId, boolean refresh) {
        return summaryService.summarizeShop(shopId, refresh);
    }

    @Override
    public boolean liveMode() {
        return aiProperties.usable();
    }

    /** Conversation identifiers are namespaced by the authenticated owner before touching storage. */
    private static String scopedConversation(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) return null;
        var user = UserHolder.getUser();
        return user == null || user.getId() == null ? null : "user-" + user.getId() + "-" + conversationId;
    }
}
