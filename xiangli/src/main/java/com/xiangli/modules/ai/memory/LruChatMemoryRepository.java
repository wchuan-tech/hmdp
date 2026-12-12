package com.xiangli.modules.ai.memory;

import org.springframework.ai.chat.memory.ChatMemoryRepository;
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
 * 将来换 Redis/JDBC 时，只要提供另一个 {@link ChatMemoryRepository} bean，
 * {@link AiChatMemory} 不用改。
 */
public class LruChatMemoryRepository implements ChatMemoryRepository {

    private final int capacity;

    /** accessOrder=true：每次读写都会把该会话挪到队尾，队头即最久未使用 */
    private final Map<String, List<Message>> store;

    public LruChatMemoryRepository(int capacity) {
        this.capacity = Math.max(1, capacity);
        this.store = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, List<Message>> eldest) {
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
        List<Message> messages = store.get(conversationId);
        return messages == null ? List.of() : new ArrayList<>(messages);
    }

    @Override
    public synchronized void saveAll(String conversationId, List<Message> messages) {
        store.put(conversationId, new ArrayList<>(messages));
    }

    @Override
    public synchronized void deleteByConversationId(String conversationId) {
        store.remove(conversationId);
    }

    public int capacity() {
        return capacity;
    }
}
