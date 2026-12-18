package com.xiangli.common.cache;

import com.xiangli.modules.shop.entity.Shop;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CacheClientTest {

    @SuppressWarnings("unchecked")
    @Test
    void rebuildReleasesLockWhenOwnerTokenStillMatches() {
        Fixture fixture = new Fixture();

        Shop cached = fixture.query();
        String ownerToken = fixture.lockValue.get();

        assertEquals("cached", cached.getName());
        assertNotNull(ownerToken);
        assertNotEquals("1", ownerToken);
        fixture.rebuildTask.get().run();

        assertNull(fixture.lockValue.get());
        assertTrue(fixture.unlockScript.get().contains("redis.call('get', KEYS[1]) == ARGV[1]"));
        assertTrue(fixture.unlockScript.get().contains("redis.call('del', KEYS[1])"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void expiredOwnersUnlockDoesNotDeleteLockAcquiredByAnotherOwner() {
        Fixture fixture = new Fixture();

        fixture.query();
        String oldOwnerToken = fixture.lockValue.get();
        assertNotNull(oldOwnerToken);

        // Simulate the original lease expiring and another instance acquiring the same key.
        fixture.lockValue.set("new-owner-token");
        fixture.rebuildTask.get().run();

        assertEquals("new-owner-token", fixture.lockValue.get());
        assertNotEquals(oldOwnerToken, fixture.lockValue.get());
    }

    @Test
    void redisFailureDuringUnlockDoesNotEscapeRebuildTask() {
        Fixture fixture = new Fixture();
        fixture.failUnlock.set(true);

        Shop cached = fixture.query();
        assertEquals("cached", cached.getName());
        assertDoesNotThrow(() -> fixture.rebuildTask.get().run());
    }

    private static final class Fixture {
        private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
        private final ValueOperations<String, String> values = mock(ValueOperations.class);
        private final ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
        private final AtomicReference<String> lockValue = new AtomicReference<>();
        private final AtomicReference<Runnable> rebuildTask = new AtomicReference<>();
        private final AtomicReference<String> unlockScript = new AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicBoolean failUnlock =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final CacheClient client;

        @SuppressWarnings("unchecked")
        private Fixture() {
            RedisData data = new RedisData();
            data.setData(new Shop().setId(7L).setName("cached"));
            data.setExpireTime(LocalDateTime.now().minusMinutes(1));
            String expiredCache = cn.hutool.json.JSONUtil.toJsonStr(data);

            when(redis.opsForValue()).thenReturn(values);
            when(values.get("cache:shop:7")).thenReturn(expiredCache);
            when(values.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
                    .thenAnswer(call -> {
                        String token = call.getArgument(1);
                        return lockValue.compareAndSet(null, token);
                    });
            doAnswer(call -> {
                rebuildTask.set(call.getArgument(0));
                return null;
            }).when(executor).execute(any(Runnable.class));
            doAnswer(call -> {
                if (failUnlock.get()) {
                    throw new IllegalStateException("Redis unavailable");
                }
                RedisScript<Long> script = call.getArgument(0);
                String expectedOwner = call.getArgument(2);
                unlockScript.set(script.getScriptAsString());
                if (expectedOwner.equals(lockValue.get())) {
                    lockValue.compareAndSet(expectedOwner, null);
                    return 1L;
                }
                return 0L;
            }).when(redis).execute(any(RedisScript.class), anyList(), any(Object[].class));

            client = new CacheClient(redis, executor);
        }

        private Shop query() {
            return client.queryWithLogicalExpire("cache:shop:", 7L, Shop.class,
                    id -> new Shop().setId(id).setName("rebuilt"), 30L, TimeUnit.MINUTES);
        }
    }
}
