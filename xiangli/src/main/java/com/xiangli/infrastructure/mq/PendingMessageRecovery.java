package com.xiangli.infrastructure.mq;

import com.xiangli.config.SeckillProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM;
import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM_GROUP;

/**
 * Pending 消息的恢复与认领（重试策略）。
 * <p>
 * 两条路径：
 * <ol>
 *   <li>{@link #recoverOwnPending}：启动时回捞自己名下未 ACK 的消息（读 {@code 0}）；</li>
 *   <li>{@link #claimIdlePending}：空闲超过阈值的消息用 XCLAIM 转移到自己名下，
 *       超过 {@code max-delivery} 的直接转死信。</li>
 * </ol>
 * 不单独起巡检线程：认领由消费循环顺带做，少一份生命周期要管。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PendingMessageRecovery {

    private final StringRedisTemplate stringRedisTemplate;
    private final SeckillProperties seckillProperties;
    private final VoucherOrderMessageHandler messageHandler;
    private final DeadLetterQueue deadLetterQueue;
    private final StreamGroupManager groupManager;

    /**
     * 回捞「自己名下」的 Pending-List（XREADGROUP ... STREAMS stream.orders 0）。
     * <p>
     * 只在启动 / 恢复阶段调一次：进程重启后，上次没来得及 ACK 的消息都在自己名下。
     * 别的消费者遗留的消息不在这里处理，交给 {@link #claimIdlePending}。
     */
    public void recoverOwnPending(String consumerName, BooleanSupplier running) {
        while (running.getAsBoolean()) {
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
                messageHandler.consume(record, consumerName);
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
    public void claimIdlePending(String consumerName) {
        if (!groupManager.isReady()) {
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
                    deadLetterQueue.deadLetter(message, consumerName);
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
                messageHandler.consume(record, consumerName);
            }
        } catch (Exception e) {
            log.warn("[{}] 认领空闲 Pending 消息失败：{}", consumerName, e.getMessage());
        }
    }
}
