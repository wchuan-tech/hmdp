package com.xiangli.modules.ai.chat;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.memory.AiChatMemory;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 对话历史的清洗与会话记忆读取。
 * <p>
 * 从 {@code AiServiceImpl} 抽出来，口径没变：只留 user/assistant、去空、单条截断 500 字、
 * 最多 10 条；记忆开启时以服务端历史为准，前端只贡献最新一句。
 */
@Component
@RequiredArgsConstructor
public class AiConversationSupport {

    /** 对话时最多带多少条历史，太多会拖长首字节时间 */
    static final int MAX_HISTORY = 10;

    /** 单条消息截断长度 */
    static final int MAX_CONTENT_CHARS = 500;

    private final AiChatMemory aiChatMemory;

    /** 只保留 user/assistant、去空、截断、限制条数——前端传什么都别全信 */
    public List<ChatMessage> sanitize(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        List<ChatMessage> list = new ArrayList<>();
        for (ChatMessage message : messages) {
            if (message == null || message.content() == null) {
                continue;
            }
            String content = message.content().trim();
            if (content.isEmpty()) {
                continue;
            }
            String role = "assistant".equals(message.role()) ? "assistant" : "user";
            list.add(new ChatMessage(role, StrUtil.maxLength(content, MAX_CONTENT_CHARS)));
        }
        if (list.size() > MAX_HISTORY) {
            return new ArrayList<>(list.subList(list.size() - MAX_HISTORY, list.size()));
        }
        return list;
    }

    /** 服务端历史 + 最新一句，再走一遍 sanitize 兜底（单条截断、条数上限） */
    public List<ChatMessage> mergeHistory(String conversationId, String latestUser) {
        List<ChatMessage> merged = new ArrayList<>(aiChatMemory.history(conversationId));
        if (StrUtil.isNotBlank(latestUser)) {
            boolean alreadyLast = !merged.isEmpty()
                    && "user".equals(merged.get(merged.size() - 1).role())
                    && latestUser.equals(merged.get(merged.size() - 1).content());
            if (!alreadyLast) {
                merged.add(new ChatMessage("user", latestUser));
            }
        }
        return sanitize(merged);
    }

    public static String lastUserText(List<ChatMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("user".equals(messages.get(i).role())) {
                return messages.get(i).content();
            }
        }
        return null;
    }

    public void clear(String conversationId) {
        aiChatMemory.clear(conversationId);
    }
}
