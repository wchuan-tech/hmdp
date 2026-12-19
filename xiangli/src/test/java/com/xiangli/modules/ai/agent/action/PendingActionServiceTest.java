package com.xiangli.modules.ai.agent.action;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiangli.modules.ai.AiProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PendingActionServiceTest {

    private static final long NOW = System.currentTimeMillis();

    private StringRedisTemplate redis;
    private ValueOperations<String, String> values;
    private ObjectMapper mapper;
    private AiProperties properties;
    private PendingActionService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        mapper = new ObjectMapper();
        properties = new AiProperties();
        service = new PendingActionService(redis, mapper, properties);
    }

    @Test
    @DisplayName("创建动作：pending TTL 5 分钟，参数原样保留；独立配置默认值正确")
    void create_stores_ttl_and_raw_args() throws Exception {
        assertEquals(300, properties.getActions().getPendingTtlSeconds());
        assertEquals(60, properties.getActions().getClaimLeaseSeconds());
        assertEquals(86400, properties.getActions().getDoneTtlSeconds());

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
    @DisplayName("claim 成功：待确认键原子改成 claim+started，租约 60s、历史/终态 TTL 86400s")
    void claim_uses_lease_and_done_ttls() throws Exception {
        String id = "a1";
        PendingAction action = action(id, 1L, NOW + 60_000);
        String raw = mapper.writeValueAsString(action);
        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(raw);
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(1L);

        PendingActionService.ActionResult result = service.claim(id, 1L);

        assertTrue(result.success());
        assertEquals("processing", result.status());
        assertEquals(id, result.action().id());

        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(redis).execute(any(RedisScript.class), keys.capture(), args.capture());
        assertEquals(List.of(
                PendingActionService.PENDING_PREFIX + id,
                PendingActionService.CLAIM_PREFIX + id,
                PendingActionService.STARTED_PREFIX + id,
                PendingActionService.DONE_PREFIX + id), keys.getValue());
        assertEquals(raw, args.getValue()[0]);
        assertEquals("60", args.getValue()[2], "claim 租约应为 60 秒");
        assertEquals("86400", args.getValue()[3], "started 历史标记应使用 done TTL，而非 pending/lease TTL");
        PendingActionService.ClaimedAction claimed =
                mapper.readValue(String.valueOf(args.getValue()[1]), PendingActionService.ClaimedAction.class);
        assertEquals(60_000L, claimed.leaseExpiresAt() - claimed.claimedAt());
    }

    @Test
    @DisplayName("成功/失败 finalize：写独立 TTL 的 done，并删除 claim/started")
    void finalize_success_and_failure_write_done() throws Exception {
        String id = "a2";
        PendingAction action = action(id, 1L, NOW + 60_000);
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(1L);

        PendingActionService.ActionResult executed = service.markExecuted(id, action);
        assertTrue(executed.success());
        assertEquals("executed", executed.status());
        verify(redis).execute(any(RedisScript.class),
                org.mockito.ArgumentMatchers.eq(List.of(
                        PendingActionService.CLAIM_PREFIX + id,
                        PendingActionService.STARTED_PREFIX + id,
                        PendingActionService.DONE_PREFIX + id)),
                any(Object[].class));

        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        when(redis.execute(any(RedisScript.class), anyList(), args.capture())).thenReturn(1L);
        PendingActionService.ActionResult failed = service.markFailed(id, action, "外部工具超时");
        assertTrue(failed.success());
        assertEquals("failed", failed.status());
        PendingActionService.DoneMarker marker =
                mapper.readValue(String.valueOf(args.getValue()[0]), PendingActionService.DoneMarker.class);
        assertEquals("failed", marker.status());
        assertEquals("外部工具超时", marker.reason());
        assertEquals("86400", args.getValue()[1], "done marker TTL 必须独立为 86400 秒");
    }

    @Test
    @DisplayName("幂等：executed 后再次 confirm 返回已处理，不再领取")
    void executed_is_not_claimed_twice() throws Exception {
        String id = "a3";
        PendingAction action = action(id, 1L, NOW + 60_000);
        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(mapper.writeValueAsString(action));
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(1L);
        assertTrue(service.claim(id, 1L).success());

        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(null);
        when(values.get(PendingActionService.DONE_PREFIX + id)).thenReturn(mapper.writeValueAsString(
                new PendingActionService.DoneMarker("executed", 1L, "favoriteShop", NOW, null)));

        PendingActionService.ActionResult second = service.claim(id, 1L);
        assertFalse(second.success());
        assertEquals("executed", second.status());
        assertEquals("该操作已处理，不能重复确认", second.message());
        verify(redis, times(1)).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    @DisplayName("failed 后再次 confirm：返回执行失败，不自动重试；视图也能区分")
    void failed_is_not_retried_automatically() throws Exception {
        String id = "a4";
        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(null);
        when(values.get(PendingActionService.DONE_PREFIX + id)).thenReturn(mapper.writeValueAsString(
                new PendingActionService.DoneMarker("failed", 1L, "favoriteShop", NOW, "工具异常")));

        PendingActionService.ActionResult confirm = service.claim(id, 1L);
        assertFalse(confirm.success());
        assertEquals("failed", confirm.status());
        assertTrue(confirm.message().contains("执行失败"));
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));

        PendingActionService.ActionResult view = service.view(id, 1L);
        assertFalse(view.success());
        assertEquals("failed", view.status());
        assertTrue(view.message().contains("工具异常"));
    }

    @Test
    @DisplayName("取消后 done=cancelled：不能再确认，状态可区分")
    void cancelled_cannot_be_confirmed() throws Exception {
        String id = "a5";
        PendingAction action = action(id, 1L, NOW + 60_000);
        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(mapper.writeValueAsString(action));
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(1L);

        PendingActionService.ActionResult cancelled = service.cancel(id, 1L);
        assertTrue(cancelled.success());
        assertEquals("cancelled", cancelled.status());

        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(null);
        when(values.get(PendingActionService.DONE_PREFIX + id)).thenReturn(mapper.writeValueAsString(
                new PendingActionService.DoneMarker("cancelled", 1L, "favoriteShop", NOW, null)));
        PendingActionService.ActionResult confirm = service.claim(id, 1L);
        assertEquals("cancelled", confirm.status());
        assertEquals("该操作已取消", confirm.message());
    }

    @Test
    @DisplayName("处理中与租约过期未知态：禁止重复执行，返回可读状态")
    void processing_and_unknown_lease_states_block_retry() throws Exception {
        String id = "a6";
        PendingAction action = action(id, 1L, NOW + 60_000);
        PendingActionService.ClaimedAction claimed = new PendingActionService.ClaimedAction(
                action, NOW, NOW + 60_000, "token");
        String claimedJson = mapper.writeValueAsString(claimed);

        when(values.get(PendingActionService.CLAIM_PREFIX + id)).thenReturn(claimedJson);
        PendingActionService.ActionResult processingConfirm = service.claim(id, 1L);
        assertEquals("processing", processingConfirm.status());
        assertTrue(processingConfirm.message().contains("处理中"));
        assertTrue(service.view(id, 1L).message().contains("处理中"));
        assertTrue(service.cancel(id, 1L).message().contains("处理中"));

        when(values.get(PendingActionService.CLAIM_PREFIX + id)).thenReturn(null);
        when(values.get(PendingActionService.STARTED_PREFIX + id)).thenReturn(claimedJson);
        PendingActionService.ActionResult unknownConfirm = service.claim(id, 1L);
        assertEquals("unknown", unknownConfirm.status());
        assertTrue(unknownConfirm.message().contains("状态未知"));
        assertTrue(unknownConfirm.message().contains("禁止自动重试"));
        assertTrue(service.view(id, 1L).message().contains("状态未知"));
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    @DisplayName("并发 confirm：Lua 只允许一个成功，第二个返回处理中")
    void concurrent_claim_only_one_wins() throws Exception {
        String id = "a7";
        PendingAction action = action(id, 1L, NOW + 60_000);
        String raw = mapper.writeValueAsString(action);
        PendingActionService.ClaimedAction claimed = new PendingActionService.ClaimedAction(
                action, NOW, NOW + 60_000, "token");
        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(raw);
        when(values.get(PendingActionService.CLAIM_PREFIX + id)).thenReturn(mapper.writeValueAsString(claimed));
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(1L, 0L);

        PendingActionService.ActionResult first = service.claim(id, 1L);
        PendingActionService.ActionResult second = service.claim(id, 1L);

        assertTrue(first.success());
        assertFalse(second.success());
        assertEquals("processing", second.status());
        verify(redis, times(2)).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    @DisplayName("过期/他人：拒绝且不调用领取脚本")
    void expired_and_other_user_rejected() throws Exception {
        String id = "a8";
        PendingAction expired = action(id, 1L, NOW - 1);
        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(mapper.writeValueAsString(expired));

        PendingActionService.ActionResult expiredResult = service.claim(id, 1L);
        assertFalse(expiredResult.success());
        assertEquals("expired", expiredResult.status());
        assertEquals("操作已过期", expiredResult.message());
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));

        PendingAction live = action(id, 1L, NOW + 60_000);
        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(mapper.writeValueAsString(live));
        PendingActionService.ActionResult other = service.claim(id, 2L);
        assertFalse(other.success());
        assertEquals("denied", other.status());
        assertEquals("无权操作该待确认动作", other.message());
    }

    @Test
    @DisplayName("待确认键过期、done 仍在：仍返回已处理/已失败/已取消，而非不存在")
    void done_outlives_pending() throws Exception {
        String id = "a9";
        when(values.get(PendingActionService.PENDING_PREFIX + id)).thenReturn(null);
        when(values.get(PendingActionService.DONE_PREFIX + id)).thenReturn(mapper.writeValueAsString(
                new PendingActionService.DoneMarker("executed", 1L, "favoriteShop", NOW, null)));
        assertEquals("该操作已处理，不能重复确认", service.claim(id, 1L).message());

        when(values.get(PendingActionService.DONE_PREFIX + id)).thenReturn(mapper.writeValueAsString(
                new PendingActionService.DoneMarker("failed", 1L, "favoriteShop", NOW, "工具异常")));
        assertTrue(service.claim(id, 1L).message().contains("执行失败"));
    }

    @Test
    @DisplayName("Redis 异常统一兜底：view/claim/cancel/finalize 不抛异常；create 抛可识别异常")
    void redis_failure_is_converted_to_safe_failure() {
        when(values.get(anyString())).thenThrow(new RedisConnectionFailureException("redis down"));

        PendingActionService.ActionResult view = service.view("x", 1L);
        PendingActionService.ActionResult claim = service.claim("x", 1L);
        PendingActionService.ActionResult cancel = service.cancel("x", 1L);
        assertEquals("系统繁忙，请稍后重试", view.message());
        assertEquals("系统繁忙，请稍后重试", claim.message());
        assertEquals("系统繁忙，请稍后重试", cancel.message());
        assertFalse(view.success());
        assertFalse(claim.success());
        assertFalse(cancel.success());

        PendingAction action = action("x", 1L, NOW + 60_000);
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("redis down"));
        assertEquals("系统繁忙，请稍后重试", service.markExecuted("x", action).message());
        assertEquals("系统繁忙，请稍后重试", service.markFailed("x", action, "boom").message());

        doThrow(new RedisConnectionFailureException("redis down"))
                .when(values).set(anyString(), anyString(), any(Duration.class));
        assertThrows(PendingActionService.PendingActionUnavailableException.class,
                () -> service.create(1L, "conv", "favoriteShop", "{}"));
    }

    private PendingAction action(String id, long userId, long expiresAt) {
        return new PendingAction(id, userId, "conv-1", "favoriteShop", "{\"shopId\":9}", NOW, expiresAt);
    }
}
