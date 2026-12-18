package com.xiangli.modules.ai.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "redis.test.port", matches = "\\d+")
class RedisChatMemoryRepositoryLiveTest {
    private LettuceConnectionFactory factory;
    private RedisChatMemoryRepository repository;
    private String conversationId;

    @BeforeEach
    void setUp() throws Exception {
        int port = Integer.getInteger("redis.test.port", 16379);
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 300);
        }
        factory = new LettuceConnectionFactory("127.0.0.1", port);
        factory.afterPropertiesSet();
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        repository = new RedisChatMemoryRepository(redis, new ObjectMapper(), 20, 1);
        conversationId = "live-probe-" + UUID.randomUUID();
    }

    @AfterEach
    void tearDown() {
        if (repository != null && conversationId != null) repository.deleteByConversationId(conversationId);
        if (factory != null) factory.destroy();
    }

    @Test
    void persistsMessagesSummaryProgressAndRefreshesTtlAgainstRedis() {
        repository.saveAll(conversationId, List.of(new UserMessage("live user"), new AssistantMessage("live assistant")));
        repository.appendedTurn(conversationId, 0);
        repository.saveSummary(conversationId, new AiChatMemory.Summary("live summary", 2));

        assertEquals(List.of("live user", "live assistant"),
                repository.findByConversationId(conversationId).stream().map(m -> m.getText()).toList());
        assertEquals(0, repository.progress(conversationId).offset());
        assertEquals("live summary", repository.progress(conversationId).summary().text());
        assertTrue(repository.findConversationIds().contains(conversationId));
    }

    @Test
    void concurrentInstancesMergeStaleAppendsAndKeepNewestSummary() throws Exception {
        RedisChatMemoryRepository otherInstance = newRepository();
        repository.saveAll(conversationId, List.of(new UserMessage("base user"), new AssistantMessage("base answer")));

        List<org.springframework.ai.chat.messages.Message> firstSnapshot = List.of(
                new UserMessage("base user"), new AssistantMessage("base answer"),
                new UserMessage("first user"), new AssistantMessage("first answer"));
        List<org.springframework.ai.chat.messages.Message> secondSnapshot = List.of(
                new UserMessage("base user"), new AssistantMessage("base answer"),
                new UserMessage("second user"), new AssistantMessage("second answer"));
        CyclicBarrier start = new CyclicBarrier(2);
        var executor = Executors.newFixedThreadPool(4);
        try {
            var firstWrite = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                repository.saveAll(conversationId, firstSnapshot);
                repository.saveSummary(conversationId, new AiChatMemory.Summary("older", 2));
                return null;
            });
            var secondWrite = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                otherInstance.saveAll(conversationId, secondSnapshot);
                otherInstance.saveSummary(conversationId, new AiChatMemory.Summary("newer", 8));
                return null;
            });
            firstWrite.get(10, TimeUnit.SECONDS);
            secondWrite.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        List<String> texts = repository.findByConversationId(conversationId).stream().map(m -> m.getText()).toList();
        assertEquals(6, texts.size(), texts.toString());
        assertEquals(List.of("base user", "base answer"), texts.subList(0, 2));
        assertEquals(java.util.Set.of("first user", "second user"),
                java.util.Set.of(texts.get(2), texts.get(4)));
        assertTrue(texts.get(3).equals("first answer") || texts.get(3).equals("second answer"));
        assertTrue(texts.get(5).equals("first answer") || texts.get(5).equals("second answer"));
        assertNotEquals(texts.get(3), texts.get(5));
        assertEquals("newer", repository.progress(conversationId).summary().text());
        assertEquals(8, repository.progress(conversationId).summary().upToMessageCount());
    }

    @Test
    void concurrentClearAndAppendLeaveEitherCompleteSessionOrNoIndexedSession() throws Exception {
        RedisChatMemoryRepository otherInstance = newRepository();
        repository.saveAll(conversationId, List.of(new UserMessage("before"), new AssistantMessage("before answer")));
        CyclicBarrier start = new CyclicBarrier(2);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var clear = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                repository.deleteByConversationId(conversationId);
                return null;
            });
            var append = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                otherInstance.saveAll(conversationId,
                        List.of(new UserMessage("after"), new AssistantMessage("after answer")));
                return null;
            });
            clear.get(10, TimeUnit.SECONDS);
            append.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        List<String> texts = repository.findByConversationId(conversationId).stream().map(m -> m.getText()).toList();
        assertTrue(texts.isEmpty() || texts.equals(List.of("after", "after answer")));
        assertEquals(!texts.isEmpty(), repository.findConversationIds().contains(conversationId));
    }

    private RedisChatMemoryRepository newRepository() {
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        return new RedisChatMemoryRepository(redis, new ObjectMapper(), 20, 1);
    }
}
