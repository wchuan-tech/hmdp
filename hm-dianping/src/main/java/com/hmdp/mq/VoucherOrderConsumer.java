package com.hmdp.mq;

import cn.hutool.core.bean.BeanUtil;
import com.hmdp.config.SeckillProperties;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.service.IVoucherOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.hmdp.enums.SeckillKeyEnum.ORDER_LOCK;
import static com.hmdp.enums.SeckillKeyEnum.ORDER_STREAM;
import static com.hmdp.enums.SeckillKeyEnum.ORDER_STREAM_GROUP;

/**
 * 秒杀订单异步消费者。
 * <p>
 * 消息可靠性的两条腿，缺一不可：
 * <ol>
 *   <li><b>不漏</b>：主循环只读 {@code >}（新消息），所以必须另起一个巡检线程，
 *       定期用 {@code 0} 读取本消费者的 Pending-List，把“已投递但未 ACK”的消息重新处理。
 *       否则消费线程异常一次，这条消息就会永远滞留在 PEL 里，出现“Redis 扣了库存、数据库没订单”。</li>
 *   <li><b>不重</b>：Stream 是至少一次语义，巡检重试必然带来重复处理，
 *       因此靠订单表 {@code (user_id, voucher_id)} 唯一索引做幂等，
 *       重复插入抛 {@link DuplicateKeyException} 时视为已处理并正常 ACK。</li>
 * </ol>
 * 独立成一个 Bean 而不是写在 VoucherOrderServiceImpl 的内部类里，是为了让
 * {@code createVoucherOrder} 走 AOP 代理、{@code @Transactional} 生效。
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

    /** 本实例创建的消费者，供 PEL 巡检线程逐个触发重试 */
    private final List<Handler> handlers = new CopyOnWriteArrayList<>();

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
            Handler handler = new Handler(host + "-" + i);
            handlers.add(handler);
            seckillOrderExecutor.execute(handler);
        }
        startPendingScanner();
        log.info("秒杀订单消费者已启动，实例={}，消费者数={}", host, consumers);
    }

    @PreDestroy
    public void stop() {
        running = false;
        log.info("秒杀订单消费者收到停止信号，等待在途消息处理完成");
    }

    /**
     * Pending-List 巡检线程。
     * <p>
     * 消费线程可能因为数据库超时、抢锁失败、进程被 kill 等原因在 ACK 之前中断，
     * 这类消息不会出现在 {@code >} 的读取结果里，只能靠 {@code 0} 主动回捞。
     * 用独立线程而不是 {@code @Scheduled}，是为了和消费线程共用同一个停机开关。
     */
    private void startPendingScanner() {
        Thread scanner = new Thread(() -> {
            long interval = seckillProperties.getPendingScanIntervalMs();
            while (running) {
                sleepQuietly(interval);
                if (!running) {
                    return;
                }
                for (Handler handler : handlers) {
                    try {
                        handler.recoverPending();
                    } catch (Exception e) {
                        log.error("[{}] PEL 巡检失败", handler.consumerName, e);
                    }
                }
            }
        }, "seckill-pel-scanner");
        scanner.setDaemon(true);
        scanner.start();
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

        /** 防止主循环与巡检线程同时回捞同一批 PEL，造成无谓的重复处理 */
        private final AtomicBoolean recovering = new AtomicBoolean(false);

        Handler(String consumerName) {
            this.consumerName = consumerName;
        }

        @Override
        public void run() {
            // 启动时先把本消费者上次没 ACK 的消息补掉
            recoverPending();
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
                    if (records == null || records.isEmpty()) {
                        continue;
                    }
                    for (MapRecord<String, Object, Object> record : records) {
                        consume(record);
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
            stringRedisTemplate.opsForStream()
                    .acknowledge(ORDER_STREAM.key(), ORDER_STREAM_GROUP.key(), record.getId().getValue());
        }

        /**
         * 回捞本消费者的 Pending-List（XREADGROUP ... STREAMS stream.orders 0）。
         * <p>
         * 注意 {@code 0} 只读“自己名下”的 PEL：别的实例崩溃后遗留的消息需要用
         * XAUTOCLAIM 转移给存活消费者，不在这里处理。
         */
        private void recoverPending() {
            if (!recovering.compareAndSet(false, true)) {
                return;
            }
            try {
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
            } finally {
                recovering.set(false);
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
