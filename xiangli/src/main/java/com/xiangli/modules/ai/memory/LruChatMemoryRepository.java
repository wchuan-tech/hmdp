package com.xiangli.modules.ai.memory;

import org.springframework.ai.chat.messages.Message;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 带容量上限的会话存储。
 * <p>
 * Spring AI 自带的 {@code InMemoryChatMemoryRepository} 是无界 Map——
 * 每个 conversationId 都永久驻留，线上被人刷 id 就是内存泄漏。
 * 这里用 {@link LinkedHashMap} 的 access-order 实现 LRU：
 * 超过 {@code maxConversations} 时自动淘汰最久未使用的会话。
 * <p>
 * 之所以自己实现而不继承官方实现：官方那个类是 {@code final}，也不接受容量参数。
 * 原文与摘要共用一个 LRU 条目，清空或淘汰会话时一起释放。
 */
public class LruChatMemoryRepository implements AiMemoryStore {

    private final int capacity;

    private static class Session {
        List<Message> messages = List.of();
        long offset;
        AiChatMemory.Summary summary;
    }

    /** accessOrder=true：每次读写都会把该会话挪到队尾，队头即最久未使用 */
    private final Map<String, Session> store;

    public LruChatMemoryRepository(int capacity) {
        this.capacity = Math.max(1, capacity);
        this.store = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Session> eldest) {
                return size() > LruChatMemoryRepository.this.capacity;
            }
        };
    }

    @Override
    public synchronized List<String> findConversationIds() {
        return new ArrayList<>(store.keySet());
    }

    @Override
    public synchronized List<Message> findByConversationId(String conversationId) {
        Session session = store.get(conversationId);
        return session == null ? List.of() : new ArrayList<>(session.messages);
    }

    @Override
    public synchronized void saveAll(String conversationId, List<Message> messages) {
        store.computeIfAbsent(conversationId, key -> new Session()).messages = List.copyOf(messages);
    }

    public synchronized void appendedTurn(String id, int previousSize) {
        Session session = store.get(id);
        if (session != null) {
            session.offset += Math.max(0, previousSize + 2 - session.messages.size());
        }
    }

    public synchronized AiChatMemory.Progress progress(String id) {
        Session session = store.get(id);
        return session == null ? new AiChatMemory.Progress(0, null)
                : new AiChatMemory.Progress(session.offset, session.summary);
    }

    public synchronized void saveSummary(String id, AiChatMemory.Summary summary) {
        Session session = store.computeIfAbsent(id, key -> new Session());
        if (session.summary == null || summary.upToMessageCount() > session.summary.upToMessageCount()) {
            session.summary = summary;
        }
    }

    @Override
    public synchronized void deleteByConversationId(String conversationId) {
        store.remove(conversationId);
    }

    public int capacity() {
        return capacity;
    }
}
