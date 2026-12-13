package com.xiangli.modules.ai.service.impl;

import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.chat.AiChatOrchestrator;
import com.xiangli.modules.ai.chat.AiConversationSupport;
import com.xiangli.modules.ai.draft.AiDraftService;
import com.xiangli.modules.ai.dto.BlogDraft;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.dto.ChatReply;
import com.xiangli.modules.ai.dto.ShopAiSummary;
import com.xiangli.modules.ai.service.IAiService;
import com.xiangli.modules.ai.summary.AiSummaryService;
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

    @Override
    public ChatReply chat(List<ChatMessage> messages, Long shopId, String mode, String conversationId) {
        return chatOrchestrator.chat(messages, shopId, mode, conversationId);
    }

    @Override
    public void clearConversation(String conversationId) {
        conversation.clear(conversationId);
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
}
