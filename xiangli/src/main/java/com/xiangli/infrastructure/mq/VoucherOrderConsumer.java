package com.xiangli.infrastructure.mq;

import com.xiangli.modules.order.service.impl.VoucherOrderServiceImpl;

import cn.hutool.core.bean.BeanUtil;
import com.xiangli.config.SeckillProperties;
import com.xiangli.modules.order.entity.VoucherOrder;
import com.xiangli.modules.order.service.IVoucherOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.InetAddress;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_LOCK;
import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM;
import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM_DLQ;
import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM_GROUP;

/**
 * 秒杀订单异步消费者。
 * <p>
 * 消息可靠性靠两件事，缺一不可：
 * <ol>
 *   <li><b>不漏</b>：主循环只读 {@code >}（新消息），已投递未 ACK 的消息不在其中。
 *       所以每个消费者在启动时、以及消费循环的空隙里，顺带用 {@code XPENDING} +
 *       {@code XCLAIM} 认领「空闲超过阈值」的 Pending 消息（XAUTOCLAIM 的语义）。
 *       不单独起巡检线程：认领是消费者自己的事，多一个线程就多一份生命周期要管。</li>
 *   <li><b>不重</b>：Stream 是至少一次语义，认领重试必然带来重复处理，
 *       因此靠订单表 {@code (user_id, voucher_id)} 唯一索引做幂等，
 *       重复插入抛 {@link DuplicateKeyException} 时视为已处理并正常 ACK。</li>
 * </ol>
 * 独立成一个 Bean 而不是写在 VoucherOrderServiceImpl 的内部类里，是为了让
 * {@code createVoucherOrder} 走 AOP 代理、{@code @Transactional} 生效。
 * @author WChuan
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VoucherOrderConsumer {

    private final StringRedisTemplate stringRedisTemplate;
    private final RedissonClient redissonClient;
    private final IVoucherOrderService voucherOrderService;
    private final SeckillProperties seckillProperties;

    @Qualifier("seckillOrderExecutor")
    private final ThreadPoolTaskExecutor seckillOrderExecutor;

    /** 停机开关：置为 false 后，各消费线程在本次阻塞读超时后退出 */
    private volatile boolean running = true;

    /** 消费组是否就绪。stream 还没被创建时组建不出来，需要等第一条消息产生后再补建 */
    private volatile boolean groupReady = false;

    @PostConstruct
    public void start() {
        groupReady = ensureGroup();
        String host = resolveHostName();
        int consumers = seckillProperties.getConsumerThreads();
        for (int i = 0; i < consumers; i++) {
            // 消费者名带上主机名，集群部署时不同实例的 PEL 才不会互相串
            seckillOrderExecutor.execute(new Handler(host + "-" + i));
        }
        log.info("秒杀订单消费者已启动，实例={}，消费者数={}", host, consumers);
    }

    @PreDestroy
    public void stop() {
        running = false;
        log.info("秒杀订单消费者收到停止信号，等待在途消息处理完成");
    }

    /**
     * 确保消费组存在。
     * <p>
     * 从 0 开始建组：万一 stream 里已经有未被投递的消息（例如上次启动时崩溃），也不会漏掉。
     * 组已存在时 Redis 返回 BUSYGROUP，同样视为就绪。
     * 若 stream 本身还没创建（还没人下过单），这里会失败，等第一条订单 XADD 之后由消费线程重试补建。
     */
    private boolean ensureGroup() {
        try {
            stringRedisTemplate.opsForStream()
                    .createGroup(ORDER_STREAM.key(), ReadOffset.from("0"), ORDER_STREAM_GROUP.key());
            log.info("消费组 {} 创建成功", ORDER_STREAM_GROUP.key());
            return true;
        } catch (Exception e) {
            if (isGroupAlreadyExists(e)) {
                return true;
            }
            log.warn("消费组 {} 暂不可用（stream 可能还没创建），稍后重试：{}",
                    ORDER_STREAM_GROUP.key(), e.getMessage());
            return false;
        }
    }

    private static boolean isGroupAlreadyExists(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if (message != null && message.contains("BUSYGROUP")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNoGroup(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if (message != null && message.contains("NOGROUP")) {
                return true;
            }
        }
        return false;
    }

    private static String resolveHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "consumer";
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private class Handler implements Runnable {

        private final String consumerName;

        Handler(String consumerName) {
            this.consumerName = consumerName;
        }

        @Override
        public void run() {
            // 启动 / 恢复阶段：先补掉自己上次没 ACK 的，再认领别的消费者（可能已经挂掉）留下的
            recoverOwnPending();
            claimIdlePending();

            long lastClaimAt = System.currentTimeMillis();
            while (running && !Thread.currentThread().isInterrupted()) {
                try {
                    if (!groupReady) {
                        groupReady = ensureGroup();
                        if (!groupReady) {
                            sleepQuietly(seckillProperties.getRetryBackoffMillis());
                            continue;
                        }
                    }
                    List<MapRecord<String, Object, Object>> records = stringRedisTemplate.opsForStream().read(
                            Consumer.from(ORDER_STREAM_GROUP.key(), consumerName),
                            StreamReadOptions.empty()
                                    .count(seckillProperties.getBatchSize())
                                    .block(Duration.ofSeconds(seckillProperties.getPollBlockSeconds())),
                            StreamOffset.create(ORDER_STREAM.key(), ReadOffset.lastConsumed()));
                    if (records != null) {
                        for (MapRecord<String, Object, Object> record : records) {
                            consume(record);
                        }
                    }
                    // 消费循环的空隙顺带做认领，不额外起巡检线程
                    long now = System.currentTimeMillis();
                    if (now - lastClaimAt >= seckillProperties.getClaimIntervalMs()) {
                        lastClaimAt = now;
                        claimIdlePending();
                    }
                } catch (Exception e) {
                    if (!running) {
                        break;
                    }
                    if (isNoGroup(e)) {
                        // 组被删了或 stream 被清空，下一轮重新建组
                        groupReady = false;
                        sleepQuietly(seckillProperties.getRetryBackoffMillis());
                        continue;
                    }
                    log.error("[{}] 拉取秒杀消息异常，{}ms 后重试", consumerName,
                            seckillProperties.getRetryBackoffMillis(), e);
                    sleepQuietly(seckillProperties.getRetryBackoffMillis());
                }
            }
            log.info("[{}] 秒杀订单消费者已退出", consumerName);
        }

        /**
         * 处理单条消息。
         * <p>
         * 成功、或命中唯一索引（说明之前已经落库）都要 ACK；
         * 其余异常不 ACK，让消息留在 PEL 里等巡检重试。
         */
        private void consume(MapRecord<String, Object, Object> record) {
            try {
                VoucherOrder voucherOrder = BeanUtil.fillBeanWithMap(record.getValue(), new VoucherOrder(), true);
                handleVoucherOrder(voucherOrder);
                acknowledge(record);
            } catch (DuplicateKeyException e) {
                // 唯一索引 (user_id, voucher_id) 拦截：这条订单已经落过库，属于重复投递
                log.warn("[{}] 订单已存在，按幂等处理并 ACK，recordId={}", consumerName, record.getId());
                acknowledge(record);
            } catch (Exception e) {
                log.error("[{}] 订单处理失败，保留在 pending 待重试，recordId={}", consumerName, record.getId(), e);
            }
        }

        private void acknowledge(MapRecord<String, Object, Object> record) {
            acknowledge(record.getId());
        }

        private void acknowledge(RecordId recordId) {
            stringRedisTemplate.opsForStream()
                    .acknowledge(ORDER_STREAM.key(), ORDER_STREAM_GROUP.key(), recordId.getValue());
        }

        /**
         * 投递次数超过上限：转死信，不再无限重试。
         * <p>
         * 顺序很关键：<b>先成功写死信，再 ACK + 删除原消息</b>。
         * 死信写失败就留在 PEL 里等下一轮，绝不静默丢单。
         */
        private void deadLetter(PendingMessage message) {
            String recordId = message.getId().getValue();

            // 多个消费者会同时扫到同一条待死信的消息，用 SETNX 选一个执行者，
            // 否则死信队列里会出现同一条消息的多份副本
            String lockKey = "lock:dlq:" + recordId;
            Boolean locked = stringRedisTemplate.opsForValue()
                    .setIfAbsent(lockKey, "1", Duration.ofSeconds(30));
            if (!Boolean.TRUE.equals(locked)) {
                return;
            }
            try {
                List<MapRecord<String, Object, Object>> records = stringRedisTemplate.opsForStream()
                        .range(ORDER_STREAM.key(), Range.closed(recordId, recordId));
                if (records == null || records.isEmpty()) {
                    // 消息体已经被删了，只剩 PEL 残影，直接 ACK 清掉
                    acknowledge(message.getId());
                    return;
                }

                Map<String, String> dead = new LinkedHashMap<>();
                records.get(0).getValue()
                        .forEach((k, v) -> dead.put(String.valueOf(k), String.valueOf(v)));
                dead.put("_recordId", recordId);
                dead.put("_deliveryCount", String.valueOf(message.getTotalDeliveryCount()));
                dead.put("_deadAt", LocalDateTime.now().toString());

                stringRedisTemplate.opsForStream().add(ORDER_STREAM_DLQ.key(), dead);
                acknowledge(message.getId());
                stringRedisTemplate.opsForStream().delete(ORDER_STREAM.key(), recordId);
                log.error("[{}] 消息投递 {} 次仍失败，已转死信 {}，recordId={}，内容={}",
                        consumerName, message.getTotalDeliveryCount(),
                        ORDER_STREAM_DLQ.key(), recordId, dead);
            } catch (Exception e) {
                log.error("[{}] 写死信失败，消息留在 PEL 下轮再试，recordId={}", consumerName, recordId, e);
            } finally {
                stringRedisTemplate.delete(lockKey);
            }
        }

        /**
         * 回捞「自己名下」的 Pending-List（XREADGROUP ... STREAMS stream.orders 0）。
         * <p>
         * 只在启动 / 恢复阶段调一次：进程重启后，上次没来得及 ACK 的消息都在自己名下，
         * 直接读 {@code 0} 就能补掉。别的消费者遗留的消息不在这里处理，
         * 交给 {@link #claimIdlePending()} 认领。
         */
        private void recoverOwnPending() {
            while (running) {
                List<MapRecord<String, Object, Object>> records;
                try {
                    records = stringRedisTemplate.opsForStream().read(
                            Consumer.from(ORDER_STREAM_GROUP.key(), consumerName),
                            StreamReadOptions.empty().count(seckillProperties.getBatchSize()),
                            StreamOffset.create(ORDER_STREAM.key(), ReadOffset.from("0")));
                } catch (Exception e) {
                    log.error("[{}] 读取 PEL 失败", consumerName, e);
                    return;
                }
                if (records == null || records.isEmpty()) {
                    return;
                }
                for (MapRecord<String, Object, Object> record : records) {
                    consume(record);
                }
            }
        }

        /**
         * 认领「空闲超时」的 Pending 消息。
         * <p>
         * XPENDING 拿到消费组的 Pending 列表，筛出空闲时间超过阈值的 id，
         * 再用 XCLAIM 把它们转移到自己名下（语义与 XAUTOCLAIM 一致）。
         * 认领成功后 Redis 会把空闲时间归零，下次仍然失败就再等一个阈值周期。
         */
        private void claimIdlePending() {
            if (!groupReady) {
                return;
            }
            long minIdleMs = seckillProperties.getClaimMinIdleMs();
            try {
                PendingMessages pending = stringRedisTemplate.opsForStream().pending(
                        ORDER_STREAM.key(),
                        ORDER_STREAM_GROUP.key(),
                        Range.unbounded(),
                        seckillProperties.getClaimBatchSize());
                if (pending == null || pending.isEmpty()) {
                    return;
                }

                List<RecordId> stuck = new ArrayList<>();
                int maxDelivery = seckillProperties.getMaxDelivery();
                for (PendingMessage message : pending) {
                    if (message.getElapsedTimeSinceLastDelivery().toMillis() < minIdleMs) {
                        continue;
                    }
                    if (message.getTotalDeliveryCount() >= maxDelivery) {
                        // 反复失败的消息不再重试，转死信，避免毒消息占着 PEL 空转
                        deadLetter(message);
                        continue;
                    }
                    stuck.add(message.getId());
                }
                if (stuck.isEmpty()) {
                    return;
                }

                List<MapRecord<String, Object, Object>> claimed = stringRedisTemplate.opsForStream().claim(
                        ORDER_STREAM.key(),
                        ORDER_STREAM_GROUP.key(),
                        consumerName,
                        Duration.ofMillis(minIdleMs),
                        stuck.toArray(new RecordId[0]));
                if (claimed == null || claimed.isEmpty()) {
                    return;
                }
                log.info("[{}] 认领了 {} 条空闲超时的 Pending 消息", consumerName, claimed.size());
                for (MapRecord<String, Object, Object> record : claimed) {
                    consume(record);
                }
            } catch (Exception e) {
                log.warn("[{}] 认领空闲 Pending 消息失败：{}", consumerName, e.getMessage());
            }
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
}
