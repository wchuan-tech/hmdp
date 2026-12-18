package com.xiangli.common.cache;

import com.xiangli.config.CacheExecutorConfig;

import cn.hutool.core.util.BooleanUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.xiangli.common.constant.RedisConstants.CACHE_NULL_TTL;
import static com.xiangli.common.constant.RedisConstants.LOCK_SHOP_KEY;

/**
 * 缓存读写工具。
 * <p>
 * 封装两种常用的缓存读写模式：
 * <ul>
 *   <li>{@link #queryWithPassThrough}：Cache Aside + 空值缓存，解决<b>缓存穿透</b>；</li>
 *   <li>{@link #queryWithLogicalExpire}：value 内自带过期时间、key 永不失效，
 *       解决<b>缓存击穿</b>——过期后先返回旧数据，再由单个线程异步重建。</li>
 * </ul>
 * 两种模式都要求调用方传入回源方法（{@code dbFallback}），避免工具类依赖具体 Service。
 */
@Slf4j
@Component
public class CacheClient {

    private static final DefaultRedisScript<Long> UNLOCK_IF_OWNER = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then "
                    + "return redis.call('del', KEYS[1]) else return 0 end", Long.class);

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 缓存重建线程池，由 {@code CacheExecutorConfig} 定义。
     * 重建是后台动作，不能占用请求线程。
     */
    private final ThreadPoolTaskExecutor cacheRebuildExecutor;

    public CacheClient(StringRedisTemplate stringRedisTemplate,
                       @Qualifier("cacheRebuildExecutor") ThreadPoolTaskExecutor cacheRebuildExecutor) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.cacheRebuildExecutor = cacheRebuildExecutor;
    }

    /**
     * 写入缓存并设置 Redis 原生过期时间（物理过期）。
     */
    public void set(String key, Object value, Long time, TimeUnit unit) {
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(value), time, unit);
    }

    /**
     * 写入缓存，但不设置 Redis 过期时间，而是把过期时间写进 value（逻辑过期）。
     * <p>
     * 这样 key 永远不会消失，读取方看到“已过期”时返回旧值并触发重建，
     * 不会出现“缓存失效瞬间大量请求打到数据库”的击穿。
     */
    public void setWithLogicalExpire(String key, Object value, Long time, TimeUnit unit) {
        RedisData redisData = new RedisData();
        redisData.setData(value);
        redisData.setExpireTime(LocalDateTime.now().plusSeconds(unit.toSeconds(time)));
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(redisData));
    }

    /**
     * 穿透防护查询：未命中回源数据库，空结果也写入缓存（短 TTL），避免同一个不存在的 id 反复打库。
     *
     * @param dbFallback 回源方法，通常传 {@code this::getById}
     * @return 缓存或数据库中的值；数据库也不存在时返回 null
     */
    public <R, ID> R queryWithPassThrough(String keyPrefix, ID id, Class<R> type,
                                          Function<ID, R> dbFallback, Long time, TimeUnit unit) {
        String key = keyPrefix + id;

        String json = stringRedisTemplate.opsForValue().get(key);
        if (StrUtil.isNotBlank(json)) {
            return JSONUtil.toBean(json, type);
        }
        // 命中空值缓存（空串）：说明数据库里也没有，直接返回，不再回源
        if (json != null) {
            return null;
        }

        R r = dbFallback.apply(id);
        if (r == null) {
            stringRedisTemplate.opsForValue().set(key, "", CACHE_NULL_TTL, TimeUnit.MINUTES);
            return null;
        }

        this.set(key, r, time, unit);
        return r;
    }

    /**
     * 击穿防护查询：缓存未过期直接返回；已过期则返回旧值，并异步重建。
     * <p>
     * 注意两点：
     * <ol>
     *   <li>缓存必须<b>提前预热</b>，未命中时这里直接返回 null，不会回源数据库；</li>
     *   <li>重建用互斥锁保护，同一时刻只有一个线程回源，其他线程继续拿旧数据。</li>
     * </ol>
     *
     * @param dbFallback 回源方法，通常传 {@code this::getById}
     */
    public <R, ID> R queryWithLogicalExpire(String keyPrefix, ID id, Class<R> type,
                                            Function<ID, R> dbFallback, Long time, TimeUnit unit) {
        String key = keyPrefix + id;

        String json = stringRedisTemplate.opsForValue().get(key);
        if (StrUtil.isBlank(json)) {
            return null;
        }

        RedisData redisData = JSONUtil.toBean(json, RedisData.class);
        R r = JSONUtil.toBean((JSONObject) redisData.getData(), type);

        if (redisData.getExpireTime().isAfter(LocalDateTime.now())) {
            return r;
        }

        // 已过期：抢到锁的线程负责重建，没抢到的直接返回旧数据
        String lockKey = LOCK_SHOP_KEY + id;
        String ownerToken = tryLock(lockKey);
        if (ownerToken != null) {
            try {
                cacheRebuildExecutor.execute(() -> {
                    try {
                        R fresh = dbFallback.apply(id);
                        this.setWithLogicalExpire(key, fresh, time, unit);
                    } catch (Exception e) {
                        log.error("缓存重建失败, key={}", key, e);
                    } finally {
                        unlockSafely(lockKey, ownerToken);
                    }
                });
            } catch (RuntimeException e) {
                // 提交失败时不影响当前请求拿到旧缓存，同时归还仍属于本次请求的锁。
                log.warn("缓存重建任务提交失败, key={}", key, e);
                unlockSafely(lockKey, ownerToken);
            }
        }
        return r;
    }

    private String tryLock(String key) {
        String ownerToken = UUID.randomUUID().toString();
        Boolean acquired = stringRedisTemplate.opsForValue()
                .setIfAbsent(key, ownerToken, 10L, TimeUnit.SECONDS);
        return BooleanUtil.isTrue(acquired) ? ownerToken : null;
    }

    private void unlockSafely(String key, String ownerToken) {
        try {
            stringRedisTemplate.execute(UNLOCK_IF_OWNER, List.of(key), ownerToken);
        } catch (RuntimeException e) {
            // 锁可能已过期或 Redis 暂时不可用，不让释放失败覆盖缓存读取/回源结果。
            log.warn("缓存重建锁释放失败, key={}", key, e);
        }
    }
}
