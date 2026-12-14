package com.xiangli.modules.shop.service.impl;

import com.xiangli.integration.AbstractIntegrationTest;

import com.xiangli.common.constant.RedisConstants;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
class ShopCacheScanIntegrationTest extends AbstractIntegrationTest {
    @Resource private StringRedisTemplate redis;

    @Test
    void clearsMultipleBatchesWithoutTouchingOtherKeys() {
        Map<String, String> entries = new HashMap<>();
        for (int i = 0; i < 600; i++) {
            entries.put(RedisConstants.CACHE_SHOP_KEY + i, "cached");
        }
        redis.opsForValue().multiSet(entries);
        redis.opsForValue().set("cache:shop-type:other", "keep");
        try {
            assertTrue(ShopSyncServiceImpl.clearCacheEntries(redis) >= 600);
            assertEquals(0L, redis.countExistingKeys(entries.keySet()));
            assertEquals("keep", redis.opsForValue().get("cache:shop-type:other"));
        } finally {
            redis.delete("cache:shop-type:other");
        }
    }
}
