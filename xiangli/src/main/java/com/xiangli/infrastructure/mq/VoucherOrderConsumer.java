package com.xiangli.infrastructure.mq;

import com.xiangli.config.SeckillProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

/**
 * 秒杀订单异步消费者（门面）。
 * <p>
 * 只负责生命周期：建组、按配置起 N 个 {@link VoucherOrderStreamPoller}、优雅停机。
 * 消息可靠性靠两件事，缺一不可：
 * <ol>
 *   <li><b>不漏</b>：主循环只读 {@code >}（新消息），已投递未 ACK 的消息不在其中；
 *       每个消费者在启动时、以及消费循环的空隙里，用 XPENDING + XCLAIM 认领空闲超时的消息。</li>
 *   <li><b>不重</b>：Stream 是至少一次语义，靠订单表 {@code (user_id, voucher_id)} 唯一索引做幂等，
 *       重复插入抛 {@code DuplicateKeyException} 时视为已处理并正常 ACK。</li>
 * </ol>
 * 独立成 Bean 而不是写在 VoucherOrderServiceImpl 内部类里，是为了让
 * {@code createVoucherOrder} 走 AOP 代理、{@code @Transactional} 生效。
 * @author WChuan
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VoucherOrderConsumer {

    private final StringRedisTemplate stringRedisTemplate;
    private final SeckillProperties seckillProperties;
    private final StreamGroupManager groupManager;
    private final VoucherOrderMessageHandler messageHandler;
    private final PendingMessageRecovery recovery;

    @Qualifier("seckillOrderExecutor")
    private final ThreadPoolTaskExecutor seckillOrderExecutor;

    /** 停机开关：置为 false 后，各消费线程在本次阻塞读超时后退出 */
    private volatile boolean running = true;

    @PostConstruct
    public void start() {
        groupManager.ensureReady();
        String host = StreamGroupManager.resolveHostName();
        int consumers = seckillProperties.getConsumerThreads();
        for (int i = 0; i < consumers; i++) {
            // 消费者名带上主机名，集群部署时不同实例的 PEL 才不会互相串
            seckillOrderExecutor.execute(new VoucherOrderStreamPoller(
                    host + "-" + i, stringRedisTemplate, seckillProperties,
                    groupManager, messageHandler, recovery, () -> running));
        }
        log.info("秒杀订单消费者已启动，实例={}，消费者数={}", host, consumers);
    }

    @PreDestroy
    public void stop() {
        running = false;
        log.info("秒杀订单消费者收到停止信号，等待在途消息处理完成");
    }
}
