package com.xiangli.modules.ai.service;

import com.xiangli.common.result.Result;
import com.xiangli.modules.ai.dto.BlogDraft;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.dto.ChatRequest;
import com.xiangli.modules.ai.dto.ChatReply;
import com.xiangli.modules.ai.dto.ShopAiSummary;
import org.springframework.ai.content.Media;

import java.util.List;

/**
 * AI 能力服务。
 * <p>
 * 所有方法都**不抛异常给上层**：没有 Key、调用超时、返回格式异常时统一降级成
 * 规则兜底结果，并在返回值里用 {@code fallback=true} 标记，保证页面不会白屏。
 */
public interface IAiService {

    /**
     * 根据店铺信息 + 关键词生成一段探店笔记草稿。
     *
     * @param shopId   店铺 id
     * @param keywords 用户关键词，可为空
     * @param style    语气风格，可为空
     */
    BlogDraft draftBlog(Long shopId, String keywords, String style);

    /**
     * 把一家店的评价汇总成「一句话总结 + 优点 + 槽点」。
     *
     * @param shopId  店铺 id
     * @param refresh 是否跳过缓存重新生成
     */
    ShopAiSummary summarizeShop(Long shopId, boolean refresh);

    /** 请求层防滥用上限独立于实际的对话预算。 */
    Result chat(ChatRequest request);

    /**
     * 多轮对话。
     *
     * @param messages 历史消息（只接受 user / assistant）
     * @param shopId   当前浏览的店铺，可为空
     */
    default ChatReply chat(List<ChatMessage> messages, Long shopId) {
        return chat(messages, shopId, null, null);
    }

    /**
     * 多轮对话，可指定处理路径。
     *
     * @param mode 已废弃（统一走 Agent），保留仅为兼容旧调用方
     */
    default ChatReply chat(List<ChatMessage> messages, Long shopId, String mode) {
        return chat(messages, shopId, mode, null);
    }

    /**
     * 多轮对话，可指定处理路径与会话 id。
     * <p>
     * 路由分三条：简单回答、单 Agent 循环、Plan-And-Execute，
     * 判定逻辑见 {@code AiChatOrchestrator}（L4 之后统一走单 Agent，不再做意图路由）。
     * 传了 {@code conversationId} 且开启记忆时，历史由服务端维护，前端只需带最新一句话。
     *
     * @param mode           已废弃（统一走 Agent），保留仅为兼容旧调用方
     * @param conversationId 服务端会话 id；为空则退回前端回放历史
     */
    ChatReply chat(List<ChatMessage> messages, Long shopId, String mode, String conversationId);

    ChatReply chat(List<ChatMessage> messages, Long shopId, String mode, String conversationId, List<Media> media);

    /** 清空某个会话的服务端记忆 */
    void clearConversation(String conversationId);

    /** 当前是否接入了真实模型；false 表示前端应显示「演示模式」 */
    boolean liveMode();
}
