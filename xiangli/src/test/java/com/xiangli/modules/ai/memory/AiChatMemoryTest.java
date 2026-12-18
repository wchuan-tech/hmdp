package com.xiangli.modules.ai.memory;

import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.ChatMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话记忆的单元测试：窗口截断、LRU 淘汰、内容清洗、清空。
 * 全部跑在进程内，不需要模型也不需要 Redis。
 */
class AiChatMemoryTest {

    private AiProperties properties;
    private LruChatMemoryRepository repository;
    private AiChatMemory memory;

    @BeforeEach
    void setUp() {
        properties = new AiProperties();
        properties.getMemory().setMaxMessages(4);
        properties.getMemory().setMaxConversations(100);
        repository = new LruChatMemoryRepository(properties.getMemory().getMaxConversations());
        memory = new AiChatMemory(repository, properties);
    }

    @Test
    @DisplayName("窗口截断：超过 maxMessages 后只保留最近几条")
    void window_keeps_latest_messages() {
        memory.addTurn("c1", "问题一", "回答一");
        memory.addTurn("c1", "问题二", "回答二");
        memory.addTurn("c1", "问题三", "回答三");

        List<ChatMessage> history = memory.history("c1");

        assertEquals(4, history.size(), "maxMessages=4，6 条应被截成 4 条");
        assertEquals("问题三", history.get(history.size() - 2).content());
        assertEquals("回答三", history.get(history.size() - 1).content());
    }

    @Test
    @DisplayName("LRU：超过 maxConversations 后淘汰最久未使用的会话")
    void lru_evicts_least_recently_used() {
        AiChatMemory small = new AiChatMemory(new LruChatMemoryRepository(2), properties);
        small.addTurn("a", "问 a", "答 a");
        small.addTurn("b", "问 b", "答 b");

        // 访问一次 a，让它变成「最近使用」；之后 b 才是队头
        assertFalse(small.history("a").isEmpty());

        small.addTurn("c", "问 c", "答 c");

        assertFalse(small.history("a").isEmpty(), "a 刚被访问过，应保留");
        assertTrue(small.history("b").isEmpty(), "b 最久未使用，应被淘汰");
        assertFalse(small.history("c").isEmpty());
    }

    @Test
    @DisplayName("清洗：超长内容截断，空白内容不入库")
    void sanitize_truncates_and_drops_blank() {
        memory.addTurn("c1", "问题", "   ");
        assertTrue(memory.history("c1").isEmpty());
        memory.addTurn("c1", "问题", "长".repeat(5000));
        var history = memory.history("c1");
        assertEquals(2, history.size());
        assertEquals(2000, history.getLast().content().length());
        assertTrue(history.getLast().content().endsWith("…(已截断)"));
    }

    @Test
    @DisplayName("清空：clear 后历史为空")
    void clear_removes_history() {
        memory.addTurn("c1", "问题", "回答");
        memory.clear("c1");

        assertTrue(memory.history("c1").isEmpty());
    }

    @Test
    @DisplayName("空会话 id 直接忽略，不抛异常")
    void blank_conversation_is_ignored() {
        memory.addTurn("  ", "问题", "回答");
        memory.clear(null);

        assertTrue(memory.history("  ").isEmpty());
    }

    @Test
    @DisplayName("不同会话写入不使用全局锁串行化")
    void independent_conversations_can_write_concurrently() throws Exception {
        CountDownLatch readers = new CountDownLatch(2);
        LruChatMemoryRepository coordinated = new LruChatMemoryRepository(100) {
            @Override
            public List<org.springframework.ai.chat.messages.Message> findByConversationId(String id) {
                readers.countDown();
                try {
                    if (!readers.await(2, TimeUnit.SECONDS)) {
                        throw new AssertionError("different conversations were serialized on a global lock");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                return super.findByConversationId(id);
            }
        };
        AiChatMemory concurrentMemory = new AiChatMemory(coordinated, properties);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> concurrentMemory.addTurn("first", "q1", "a1"));
            var second = executor.submit(() -> concurrentMemory.addTurn("second", "q2", "a2"));
            first.get(3, TimeUnit.SECONDS);
            second.get(3, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        assertEquals(2, concurrentMemory.history("first").size());
        assertEquals(2, concurrentMemory.history("second").size());
    }
}
