package com.xiangli.infrastructure.mq;

import com.xiangli.config.SeckillProperties;
import com.xiangli.modules.order.entity.VoucherOrder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM;
import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM_DLQ;
import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM_GROUP;

/**
 * 死信队列：投递次数超限的消息转存到 DLQ，不再无限重试。
 * <p>
 * 顺序很关键：<b>先成功写死信，再 ACK + 删除原消息</b>。
 * 死信写失败就留在 PEL 里等下一轮，绝不静默丢单。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeadLetterQueue {

    private final StringRedisTemplate stringRedisTemplate;

    public void deadLetter(PendingMessage message, String consumerName) {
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

    private void acknowledge(RecordId recordId) {
        stringRedisTemplate.opsForStream()
                .acknowledge(ORDER_STREAM.key(), ORDER_STREAM_GROUP.key(), recordId.getValue());
    }
}
