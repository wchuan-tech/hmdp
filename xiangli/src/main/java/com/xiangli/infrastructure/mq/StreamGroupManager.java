package com.xiangli.infrastructure.mq;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.net.InetAddress;

import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM;
import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM_GROUP;

/**
 * 消费组建组与状态管理。
 * <p>
 * 组是否就绪是<b>全局状态</b>：多个消费线程共享一份，不能每个线程各建各的。
 * 从 {@code VoucherOrderConsumer} 抽出来后，状态也收敛到这里，
 * 换来的好处是「建组 / 识别 BUSYGROUP / 识别 NOGROUP」只有一处实现。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StreamGroupManager {

    private final StringRedisTemplate stringRedisTemplate;

    /** 消费组是否就绪。stream 还没被创建时组建不出来，需要等第一条消息产生后再补建 */
    private volatile boolean ready = false;

    public boolean isReady() {
        return ready;
    }

    /** 组被删或 stream 被清空时调用，下一轮会重新建组 */
    public void markNotReady() {
        ready = false;
    }

    /**
     * 确保消费组存在。
     * <p>
     * 从 0 开始建组：万一 stream 里已经有未被投递的消息（例如上次启动时崩溃），也不会漏掉。
     * 组已存在时 Redis 返回 BUSYGROUP，同样视为就绪。
     * 若 stream 本身还没创建（还没人下过单），这里会失败，等第一条订单 XADD 之后由消费线程重试补建。
     */
    public boolean ensureReady() {
        if (ready) {
            return true;
        }
        try {
            stringRedisTemplate.opsForStream()
                    .createGroup(ORDER_STREAM.key(), ReadOffset.from("0"), ORDER_STREAM_GROUP.key());
            log.info("消费组 {} 创建成功", ORDER_STREAM_GROUP.key());
            ready = true;
            return true;
        } catch (Exception e) {
            if (isGroupAlreadyExists(e)) {
                ready = true;
                return true;
            }
            log.warn("消费组 {} 暂不可用（stream 可能还没创建），稍后重试：{}",
                    ORDER_STREAM_GROUP.key(), e.getMessage());
            return false;
        }
    }

    public static boolean isGroupAlreadyExists(Throwable e) {
        return contains(e, "BUSYGROUP");
    }

    public static boolean isNoGroup(Throwable e) {
        return contains(e, "NOGROUP");
    }

    private static boolean contains(Throwable e, String token) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if (message != null && message.contains(token)) {
                return true;
            }
        }
        return false;
    }

    /** 消费者名带主机名，集群部署时不同实例的 PEL 才不会互相串 */
    public static String resolveHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "consumer";
        }
    }

    public static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
