package com.xiangli.modules.ai.chat;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.memory.AiChatMemory;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/** 过滤非法角色和空白消息，限制历史单条长度。当前问题保留全文，整轮预算交给 HistoryCompactor。 */
@Component
@RequiredArgsConstructor
public class AiConversationSupport {
    private final AiChatMemory aiChatMemory;
    private final AiProperties properties;

    public List<ChatMessage> sanitize(List<ChatMessage> messages) {
        return normalize(messages, properties.getContext().getMaxMessageChars());
    }

    public static List<ChatMessage> normalize(List<ChatMessage> messages, int maxChars) {
        List<ChatMessage> result = new ArrayList<>();
        if (messages == null) return result;
        String role = null;
        StringBuilder text = new StringBuilder();
        for (ChatMessage message : messages) {
            if (message == null || StrUtil.isBlank(message.content())
                    || !("user".equals(message.role()) || "assistant".equals(message.role()))) continue;
            if (role == null && "assistant".equals(message.role())) continue;
            if (role != null && !role.equals(message.role())) {
                result.add(new ChatMessage(role, text.toString()).limited(maxChars));
                text.setLength(0);
            }
            role = message.role();
            if (!text.isEmpty()) text.append('\n');
            text.append(message.content().strip());
        }
        if (role != null) {
            ChatMessage last = new ChatMessage(role, text.toString());
            result.add("user".equals(role) ? last : last.limited(maxChars));
        }
        return result;
    }

    /** 服务端历史只追加当前问题，不重复回放前端历史。 */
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
