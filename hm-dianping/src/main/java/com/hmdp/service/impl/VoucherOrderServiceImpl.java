package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.mq.VoucherOrderConsumer;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.utils.UserHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;

/**
 * <p>
 * 秒杀下单服务实现
 * </p>
 * <p>
 * 一次秒杀分两段：
 * <ol>
 *   <li>请求线程：执行 {@code seckill.lua} 做 Redis 原子预扣减（判库存、判一人一单、扣库存、记用户、XADD），
 *       成功后立即返回订单号，不等数据库；</li>
 *   <li>后台线程：{@link VoucherOrderConsumer} 消费 {@code stream.orders}，加分布式锁后走事务落库。</li>
 * </ol>
 * 两段之间通过 Redis Stream 解耦，请求链路只依赖 Redis。
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {

    private static final DefaultRedisScript<Long> SECKILL_SCRIPT;

    static {
        SECKILL_SCRIPT = new DefaultRedisScript<>();
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }

    private final ISeckillVoucherService seckillVoucherService;
    private final RedisIdWorker redisIdWorker;
    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 秒杀入口：只做 Redis 预扣减，落库交给 {@link VoucherOrderConsumer} 异步完成。
     * <p>
     * 脚本返回 0 表示拿到资格，此时订单号已经随 XADD 进入 stream.orders，
     * 直接返回给前端即可，不需要也不应该在这里拿事务代理。
     */
    @Override
    public Result seckillVoucher(Long voucherId) {
        Long userId = UserHolder.getUser().getId();
        long orderId = redisIdWorker.nextId("order");

        Long result = stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Collections.emptyList(),
                voucherId.toString(), userId.toString(), String.valueOf(orderId));

        if (result == null) {
            log.error("秒杀脚本返回 null，voucherId={}, userId={}", voucherId, userId);
            return Result.fail("秒杀失败，请稍后重试");
        }

        int r = result.intValue();
        if (r != 0) {
            return Result.fail(r == 1 ? "库存不足" : "不能重复下单");
        }
        return Result.ok(orderId);
    }

    /**
     * 真正的落库，由 {@link VoucherOrderConsumer} 调用。
     * <p>
     * 必须从别的 Bean 调用，走的是容器里的 AOP 代理，事务才会生效；
     * 同类内部调用（this.createVoucherOrder）不会触发事务。
     */
    @Override
    @Transactional
    public void createVoucherOrder(VoucherOrder voucherOrder) {
        Long userId = voucherOrder.getUserId();

        // 一人一单兜底：Lua 层已经拦过一次，这里防消息重投
        // MyBatis-Plus 3.5 起 count() 返回 Long
        Long count = query()
                .eq("user_id", userId)
                .eq("voucher_id", voucherOrder.getVoucherId())
                .count();
        if (count > 0) {
            log.warn("用户 {} 已购买券 {}，忽略重复消息", userId, voucherOrder.getVoucherId());
            return;
        }

        // 乐观扣减兜底：stock > 0 作为更新条件，天然防超卖
        boolean success = seckillVoucherService.update()
                .setSql("stock = stock - 1")
                .eq("voucher_id", voucherOrder.getVoucherId())
                .gt("stock", 0)
                .update();
        if (!success) {
            log.warn("券 {} 库存不足，下单失败，userId={}", voucherOrder.getVoucherId(), userId);
            return;
        }

        save(voucherOrder);
    }
}
