package com.xiangli.infrastructure.mq;

import cn.hutool.core.bean.BeanUtil;
import com.xiangli.config.SeckillProperties;
import com.xiangli.modules.order.entity.VoucherOrder;
import com.xiangli.modules.order.service.IVoucherOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_LOCK;
import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM;
import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM_GROUP;

/**
 * 单条消息的处理：反序列化 → 按用户加锁 → 事务落库 → ACK。
 * <p>
 * ACK 规则（拆分前后完全一致）：
 * <ul>
 *   <li>成功：ACK；</li>
 *   <li>命中唯一索引 {@link DuplicateKeyException}：说明之前已落库，按幂等 ACK；</li>
 *   <li>其他异常：<b>不 ACK</b>，消息留在 PEL 里等巡检重试。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VoucherOrderMessageHandler {

    private final StringRedisTemplate stringRedisTemplate;
    private final RedissonClient redissonClient;
    private final IVoucherOrderService voucherOrderService;
    private final SeckillProperties seckillProperties;

    public void consume(MapRecord<String, Object, Object> record, String consumerName) {
        try {
            VoucherOrder voucherOrder = BeanUtil.fillBeanWithMap(record.getValue(), new VoucherOrder(), true);
            handleVoucherOrder(voucherOrder);
            acknowledge(record.getId());
        } catch (DuplicateKeyException e) {
            // 唯一索引 (user_id, voucher_id) 拦截：这条订单已经落过库，属于重复投递
            log.warn("[{}] 订单已存在，按幂等处理并 ACK，recordId={}", consumerName, record.getId());
            acknowledge(record.getId());
        } catch (Exception e) {
            log.error("[{}] 订单处理失败，保留在 pending 待重试，recordId={}", consumerName, record.getId(), e);
        }
    }

    /**
     * 按用户加锁 + 事务落库。
     * <p>
     * 这里调用的是注入进来的 {@link IVoucherOrderService}（容器内的 AOP 代理），
     * 所以 {@code createVoucherOrder} 上的 {@code @Transactional} 会生效。
     */
    private void handleVoucherOrder(VoucherOrder voucherOrder) throws InterruptedException {
        RLock lock = redissonClient.getLock(ORDER_LOCK.key(voucherOrder.getUserId()));
        // 只传等待时间，不传 leaseTime -> 启用 Redisson 看门狗自动续期
        boolean locked;
        try {
            locked = lock.tryLock(seckillProperties.getLockWaitSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
        if (!locked) {
            // 抛出去 -> 不 ACK -> 消息留在 pending，等巡检重试，绝不静默丢单
            throw new IllegalStateException("获取下单锁失败，userId=" + voucherOrder.getUserId());
        }
        try {
            voucherOrderService.createVoucherOrder(voucherOrder);
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    public void acknowledge(RecordId recordId) {
        stringRedisTemplate.opsForStream()
                .acknowledge(ORDER_STREAM.key(), ORDER_STREAM_GROUP.key(), recordId.getValue());
    }
}
