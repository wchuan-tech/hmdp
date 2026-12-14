package com.xiangli.infrastructure.mq;

import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM;
import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM_GROUP;

@Component
@RequiredArgsConstructor
public class OrderStreamAcknowledger {
    private static final DefaultRedisScript<Long> ACK = new DefaultRedisScript<>();
    static {
        ACK.setLocation(new ClassPathResource("ack-order.lua"));
        ACK.setResultType(Long.class);
    }

    private final StringRedisTemplate redis;

    public void acknowledge(RecordId id) {
        redis.execute(ACK, List.of(ORDER_STREAM.key()), ORDER_STREAM_GROUP.key(), id.getValue());
    }
}
