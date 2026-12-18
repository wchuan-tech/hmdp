package com.xiangli.modules.ai.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RedisChatMemoryRepositoryTest {
    @SuppressWarnings("unchecked")
    @Test
    void storesBoundedHistoryAndCompactionStateWithTtl() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RedisOperations<String, String> operations = mock(RedisOperations.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        ZSetOperations<String, String> zset = mock(ZSetOperations.class);
        AtomicReference<String> saved = new AtomicReference<>();

        when(redis.execute(any(SessionCallback.class))).thenAnswer(call -> {
            SessionCallback<?> callback = call.getArgument(0);
            return callback.execute(operations);
        });
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForZSet()).thenReturn(zset);
        when(operations.opsForValue()).thenReturn(values);
        when(operations.opsForZSet()).thenReturn(zset);
        when(operations.opsForValue()).thenReturn(values);
        when(operations.opsForZSet()).thenReturn(zset);
        when(operations.exec()).thenReturn(List.of(Boolean.TRUE));
        when(operations.hasKey(anyString())).thenAnswer(call -> saved.get() != null);
        when(values.get(anyString())).thenAnswer(call -> saved.get());
        doAnswer(call -> { saved.set(call.getArgument(1)); return null; })
                .when(values).set(anyString(), anyString(), any(Duration.class));
        when(zset.range(anyString(), anyLong(), anyLong())).thenReturn(java.util.Set.of());
        when(zset.zCard(anyString())).thenReturn(1L);

        RedisChatMemoryRepository repository = new RedisChatMemoryRepository(redis, new ObjectMapper(), 10, 30);
        repository.saveAll("c1", List.of(new UserMessage("hi")));
        repository.appendedTurn("c1", 0);
        repository.saveSummary("c1", new AiChatMemory.Summary("summary", 4));

        assertEquals("hi", repository.findByConversationId("c1").getFirst().getText());
        assertEquals(1, repository.progress("c1").offset());
        assertEquals("summary", repository.progress("c1").summary().text());
        verify(values, atLeastOnce()).set(anyString(), anyString(), eq(Duration.ofDays(30)));
        verify(operations, atLeast(3)).watch(anyString());
    }

}
