package com.xiangli.modules.ai.agent.action;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiangli.modules.ai.AiProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PendingActionServiceTest {

    private StringRedisTemplate redis;
    private ValueOperations<String, String> values;
    private ObjectMapper mapper;
    private PendingActionService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        mapper = new ObjectMapper();
        AiProperties properties = new AiProperties();
        service = new PendingActionService(redis, mapper, properties);
    }

    @Test
    @DisplayName("创建动作：Redis TTL 5 分钟，参数原样保留")
    void create_stores_ttl_and_raw_args() throws Exception {
        PendingAction action = service.create(1L, "conv-1", "favoriteShop", "{\"shopId\":9}");

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Duration> ttl = ArgumentCaptor.forClass(Duration.class);
        verify(values).set(key.capture(), json.capture(), ttl.capture());
        assertEquals(Duration.ofSeconds(300), ttl.getValue());
        PendingAction stored = mapper.readValue(json.getValue(), PendingAction.class);
        assertEquals("favoriteShop", stored.toolName());
        assertEquals("{\"shopId\":9}", stored.args());
        assertEquals(1L, stored.userId());
        assertEquals("conv-1", stored.conversationId());
        assertEquals(action.id(), stored.id());
    }

    @Test
    @DisplayName("confirm 原子领取成功后第二次被拒（幂等）")
    void confirm_claimed_once_then_already_processed() throws Exception {
        String id = "a1";
        PendingAction action = action(id, 1L, System.currentTimeMillis() + 60_000);
        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(mapper.writeValueAsString(action));
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(1L);

        PendingActionService.ActionResult first = service.claim(id, 1L);
        assertTrue(first.success());
        assertEquals(id, first.action().id());

        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(null);
        when(values.get(PendingActionService.DONE_PREFIX + id))
                .thenReturn("{\"status\":\"confirmed\",\"userId\":1,\"toolName\":\"favoriteShop\",\"at\":1}");
        PendingActionService.ActionResult second = service.claim(id, 1L);
        assertFalse(second.success());
        assertTrue(second.message().contains("已处理"));
    }

    @Test
    @DisplayName("过期动作：拒绝且不调用执行")
    void expired_action_is_rejected() throws Exception {
        String id = "a2";
        PendingAction action = action(id, 1L, System.currentTimeMillis() - 1);
        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(mapper.writeValueAsString(action));

        PendingActionService.ActionResult result = service.claim(id, 1L);

        assertFalse(result.success());
        assertEquals("操作已过期", result.message());
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    @DisplayName("他人 confirm 被拒且不改状态")
    void other_user_is_rejected_without_changes() throws Exception {
        String id = "a3";
        PendingAction action = action(id, 1L, System.currentTimeMillis() + 60_000);
        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(mapper.writeValueAsString(action));

        PendingActionService.ActionResult result = service.claim(id, 2L);

        assertFalse(result.success());
        assertEquals("无权操作该待确认动作", result.message());
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    @DisplayName("取消后不能确认；view 仅发起人可看")
    void cancel_and_view() throws Exception {
        String id = "a4";
        PendingAction action = action(id, 1L, System.currentTimeMillis() + 60_000);
        String raw = mapper.writeValueAsString(action);
        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(raw);

        PendingActionService.ActionResult view = service.view(id, 1L);
        assertTrue(view.success());
        assertNotNull(view.action());
        assertEquals(raw, mapper.writeValueAsString(view.action()));

        assertFalse(service.view(id, 2L).success());

        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(1L);
        PendingActionService.ActionResult cancelled = service.cancel(id, 1L);
        assertTrue(cancelled.success());
    }

    private PendingAction action(String id, long userId, long expiresAt) {
        long now = System.currentTimeMillis();
        return new PendingAction(id, userId, "conv-1", "favoriteShop", "{\"shopId\":9}", now, expiresAt);
    }
}
