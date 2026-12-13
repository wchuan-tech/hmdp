package com.xiangli.infrastructure.mq;

import com.xiangli.config.SeckillProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;

import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM;
import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM_GROUP;

/**
 * 单个消费者的拉取循环。
 * <p>
 * 只做「读 + 分发 + 调度认领」，不碰落库与死信细节：
 * <ul>
 *   <li>主循环读 {@code >}（新消息）；</li>
 *   <li>循环空隙按间隔顺带做一次 Pending 认领；</li>
 *   <li>NOGROUP（组被删 / stream 被清）重置就绪状态后重建；</li>
 *   <li>其他异常退避后重试，停机中则退出。</li>
 * </ul>
 */
@Slf4j
public class VoucherOrderStreamPoller implements Runnable {

    private final String consumerName;
    private final StringRedisTemplate stringRedisTemplate;
    private final SeckillProperties seckillProperties;
    private final StreamGroupManager groupManager;
    private final VoucherOrderMessageHandler messageHandler;
    private final PendingMessageRecovery recovery;
    private final BooleanSupplier running;

    public VoucherOrderStreamPoller(String consumerName,
                                    StringRedisTemplate stringRedisTemplate,
                                    SeckillProperties seckillProperties,
                                    StreamGroupManager groupManager,
                                    VoucherOrderMessageHandler messageHandler,
                                    PendingMessageRecovery recovery,
                                    BooleanSupplier running) {
        this.consumerName = consumerName;
        this.stringRedisTemplate = stringRedisTemplate;
        this.seckillProperties = seckillProperties;
        this.groupManager = groupManager;
        this.messageHandler = messageHandler;
        this.recovery = recovery;
        this.running = running;
    }

    @Override
    public void run() {
        // 启动 / 恢复阶段：先补掉自己上次没 ACK 的，再认领别的消费者（可能已经挂掉）留下的
        recovery.recoverOwnPending(consumerName, running);
        recovery.claimIdlePending(consumerName);

        long lastClaimAt = System.currentTimeMillis();
        while (running.getAsBoolean() && !Thread.currentThread().isInterrupted()) {
            try {
                if (!groupManager.isReady() && !groupManager.ensureReady()) {
                    StreamGroupManager.sleepQuietly(seckillProperties.getRetryBackoffMillis());
                    continue;
                }
                List<MapRecord<String, Object, Object>> records = stringRedisTemplate.opsForStream().read(
                        Consumer.from(ORDER_STREAM_GROUP.key(), consumerName),
                        StreamReadOptions.empty()
                                .count(seckillProperties.getBatchSize())
                                .block(Duration.ofSeconds(seckillProperties.getPollBlockSeconds())),
                        StreamOffset.create(ORDER_STREAM.key(), ReadOffset.lastConsumed()));
                if (records != null) {
                    for (MapRecord<String, Object, Object> record : records) {
                        messageHandler.consume(record, consumerName);
                    }
                }
                // 消费循环的空隙顺带做认领，不额外起巡检线程
                long now = System.currentTimeMillis();
                if (now - lastClaimAt >= seckillProperties.getClaimIntervalMs()) {
                    lastClaimAt = now;
                    recovery.claimIdlePending(consumerName);
                }
            } catch (Exception e) {
                if (!running.getAsBoolean()) {
                    break;
                }
                if (StreamGroupManager.isNoGroup(e)) {
                    // 组被删了或 stream 被清空，下一轮重新建组
                    groupManager.markNotReady();
                    StreamGroupManager.sleepQuietly(seckillProperties.getRetryBackoffMillis());
                    continue;
                }
                log.error("[{}] 拉取秒杀消息异常，{}ms 后重试", consumerName,
                        seckillProperties.getRetryBackoffMillis(), e);
                StreamGroupManager.sleepQuietly(seckillProperties.getRetryBackoffMillis());
            }
        }
        log.info("[{}] 秒杀订单消费者已退出", consumerName);
    }
}
