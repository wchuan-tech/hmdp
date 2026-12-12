package com.xiangli.modules.ai.service;

import com.xiangli.modules.user.entity.User;

import com.xiangli.modules.ai.dto.BlogDraft;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.dto.ChatReply;
import com.xiangli.modules.ai.dto.ShopAiSummary;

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

    /**
     * 多轮对话（自动路由）。
     *
     * @param messages 历史消息（只接受 user / assistant）
     * @param shopId   当前浏览的店铺，可为空
     */
    default ChatReply chat(List<ChatMessage> messages, Long shopId) {
        return chat(messages, shopId, null);
    }

    /**
     * 多轮对话，可指定处理路径。
     * <p>
     * 路由分三条：简单回答、单 Agent 循环、Plan-And-Execute，
     * 判定逻辑见 {@code AiIntentRouter}。
     *
     * @param mode simple / agent / plan；为空则自动判断
     */
    ChatReply chat(List<ChatMessage> messages, Long shopId, String mode);

    /** 当前是否接入了真实模型；false 表示前端应显示「演示模式」 */
    boolean liveMode();
}
