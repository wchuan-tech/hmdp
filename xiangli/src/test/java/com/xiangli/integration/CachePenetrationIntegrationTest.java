package com.xiangli.integration;

import com.xiangli.common.constant.RedisConstants;
import com.xiangli.common.result.Result;
import com.xiangli.modules.shop.mapper.ShopMapper;
import com.xiangli.modules.shop.service.IShopService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import jakarta.annotation.Resource;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 缓存穿透：查不存在的店铺两次，第二次不能再回源数据库；空值缓存必须有 TTL。
 * <p>
 * 用 {@link MockitoSpyBean} 包住 ShopMapper 统计真实 DB 调用次数，
 * 比「看日志」可靠——日志级别一改断言就失效。
 */
@Tag("integration")
class CachePenetrationIntegrationTest extends AbstractIntegrationTest {

    private static final long MISSING_SHOP_ID = 987654321L;

    @Resource private IShopService shopService;
    @Resource private StringRedisTemplate redis;

    @MockitoSpyBean private ShopMapper shopMapper;

    @AfterEach
    void tearDown() {
        redis.delete(RedisConstants.CACHE_SHOP_KEY + MISSING_SHOP_ID);
    }

    @Test
    @DisplayName("不存在的 shopId 查两次：DB 只查一次，空值缓存带 TTL")
    void missing_shop_is_cached_as_null_with_ttl() {
        redis.delete(RedisConstants.CACHE_SHOP_KEY + MISSING_SHOP_ID);

        Result first = shopService.queryById(MISSING_SHOP_ID);
        Result second = shopService.queryById(MISSING_SHOP_ID);

        assertFalse(Boolean.TRUE.equals(first.getSuccess()));
        assertFalse(Boolean.TRUE.equals(second.getSuccess()));
        verify(shopMapper, times(1)).selectById(MISSING_SHOP_ID);

        String key = RedisConstants.CACHE_SHOP_KEY + MISSING_SHOP_ID;
        String cached = redis.opsForValue().get(key);
        assertEquals("", cached, "空值应缓存为空串");

        Long ttl = redis.getExpire(key, TimeUnit.SECONDS);
        assertTrue(ttl != null && ttl > 0, "空值缓存必须有 TTL，不能永久驻留");
        assertTrue(ttl <= RedisConstants.CACHE_NULL_TTL * 60, "TTL 不应超过配置的空值缓存时长");
    }
}
