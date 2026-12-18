package com.xiangli.modules.ai.memory;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.ChatMessage;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/** 只记录完整问答。原文窗口和摘要进度一起清空、一起按 LRU 淘汰。 */
@Component
public class AiChatMemory {
    private static final int LOCK_STRIPE_COUNT = 64;
    public record Summary(String text, long upToMessageCount) {}
    public record Progress(long offset, Summary summary) {}

    private final ChatMemory chatMemory;
    private final AiMemoryStore repository;
    private final int maxMessages;
    private final int maxChars;
    private final Object[] conversationLocks = new Object[LOCK_STRIPE_COUNT];

    public AiChatMemory(AiMemoryStore repository, AiProperties properties) {
        this.repository = repository;
        this.maxChars = properties.getContext().getMaxMessageChars();
        this.maxMessages = Math.max(2, properties.getMemory().getMaxMessages() / 2 * 2);
        for (int i = 0; i < conversationLocks.length; i++) {
            conversationLocks[i] = new Object();
        }
        this.chatMemory = MessageWindowChatMemory.builder()
                .chatMemoryRepository(repository)
                .maxMessages(maxMessages)
                .build();
    }

    /**
     * 记录一轮问答。
     * <p>
     * 只在模型真正回答成功后调用：失败/降级时不写，避免留下半句话污染下一轮上下文。
     */
    public void addTurn(String conversationId, String userText, String answer) {
        if (StrUtil.isBlank(conversationId)) {
            return;
        }
        String user = clean(userText);
        String assistant = clean(answer);
        if (user == null || assistant == null) return;
        synchronized (lockFor(conversationId)) {
            int before = chatMemory.get(conversationId).size();
            chatMemory.add(conversationId, List.of(new UserMessage(user), new AssistantMessage(assistant)));
            repository.appendedTurn(conversationId, before);
        }
    }

    public Progress progress(String id) {
        return repository.progress(id);
    }

    public void saveSummary(String id, Summary summary) {
        repository.saveSummary(id, summary);
    }

    /** 读取历史；只返回 user / assistant 两种角色，其他类型一律丢弃 */
    public List<ChatMessage> history(String conversationId) {
        if (StrUtil.isBlank(conversationId)) {
            return List.of();
        }
        List<Message> messages = chatMemory.get(conversationId);
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        List<ChatMessage> result = new ArrayList<>(messages.size());
        for (Message message : messages) {
            MessageType type = message.getMessageType();
            String text = clean(message.getText());
            if (text == null) {
                continue;
            }
            if (type == MessageType.USER) {
                result.add(new ChatMessage("user", text));
            } else if (type == MessageType.ASSISTANT) {
                result.add(new ChatMessage("assistant", text));
            }
        }
        return result;
    }

    public void clear(String conversationId) {
        if (StrUtil.isNotBlank(conversationId)) {
            synchronized (lockFor(conversationId)) {
                chatMemory.clear(conversationId);
            }
        }
    }

    public int maxMessages() {
        return maxMessages;
    }

    /** 去空白 + 截断；空串返回 null，表示这条不存 */
    private String clean(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return new ChatMessage("user", trimmed).limited(maxChars).content();
    }

    /** Bounded lock striping preserves per-conversation ordering without a global write bottleneck. */
    private Object lockFor(String conversationId) {
        int hash = conversationId.hashCode();
        hash ^= hash >>> 16;
        return conversationLocks[(hash & 0x7fffffff) % LOCK_STRIPE_COUNT];
    }
}
