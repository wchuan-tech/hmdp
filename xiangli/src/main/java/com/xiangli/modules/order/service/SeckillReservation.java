package com.xiangli.modules.order.service;

import com.xiangli.common.id.RedisIdWorker;
import com.xiangli.config.SeckillProperties;
import com.xiangli.common.result.Result;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.Collections;

/** 在 Redis 中原子预扣库存并投递订单消息。返回订单号时，数据库可能尚未落单。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SeckillReservation {

    private static final DefaultRedisScript<Long> SECKILL_SCRIPT;

    static {
        SECKILL_SCRIPT = new DefaultRedisScript<>();
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }

    private final SeckillProperties properties;
    private final RedisIdWorker redisIdWorker;
    private final StringRedisTemplate stringRedisTemplate;

    public Result reserve(Long voucherId, Long userId) {
        long orderId = redisIdWorker.nextId("order");

        Long result = stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Collections.emptyList(),
                voucherId.toString(), userId.toString(), String.valueOf(orderId),
                String.valueOf(properties.getMaxStreamLength()));

        if (result == null) {
            log.error("秒杀脚本返回 null，voucherId={}, userId={}", voucherId, userId);
            return Result.fail("秒杀失败，请稍后重试");
        }

        int r = result.intValue();
        if (r == 3) {
            return Result.fail("订单处理繁忙，请稍后重试");
        }
        if (r != 0) {
            return Result.fail(r == 1 ? "库存不足" : "不能重复下单");
        }
        // 订单号 18 位，超过 JS 的安全整数范围，必须按字符串返回
        return Result.ok(String.valueOf(orderId));
    }
}
