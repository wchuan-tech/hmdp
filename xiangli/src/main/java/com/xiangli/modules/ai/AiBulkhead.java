package com.xiangli.modules.ai;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * AI 舱壁（Bulkhead）：限制同时进行的 AI 调用数量。
 * <p>
 * 为什么需要它：一次 AI 对话 0.6~5 秒，而 Tomcat 只有 500 个工作线程。
 * 不加限制时，几十个并发 AI 请求就能把线程池占满，店铺、订单这些核心接口
 * 跟着一起排队——<b>一个功能拖垮全站</b>。
 * <p>
 * 策略是「快速失败」而不是「排队」：拿不到许可立刻返回一句提示，
 * 用户马上得到反馈，线程也立刻被释放；排队反而会把 RT 越拖越长。
 * <p>
 * 指标（{@code /actuator/metrics} 可查）：
 * <ul>
 *   <li>{@code xiangli.ai.inflight}：当前正在调用模型的请求数；</li>
 *   <li>{@code xiangli.ai.rejected}：因舱壁满而被拒绝的累计请求数。</li>
 * </ul>
 */
@Slf4j
@Component
public class AiBulkhead {

    private final Semaphore semaphore;
    private final int maxConcurrent;
    private final long waitMillis;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final Counter rejected;

    public AiBulkhead(AiProperties properties, MeterRegistry meterRegistry) {
        AiProperties.Bulkhead config = properties.getBulkhead();
        this.maxConcurrent = Math.max(1, config.getMaxConcurrent());
        this.waitMillis = Math.max(0, config.getWaitMillis());
        this.semaphore = new Semaphore(maxConcurrent, true);

        Gauge.builder("xiangli.ai.inflight", inFlight, AtomicInteger::get)
                .description("正在调用模型的 AI 请求数")
                .register(meterRegistry);
        this.rejected = Counter.builder("xiangli.ai.rejected")
                .description("因 AI 舱壁已满而被拒绝的请求数")
                .register(meterRegistry);

        log.info("AI 舱壁已启用：最大并发 {}，等待 {} ms", maxConcurrent, waitMillis);
    }

    /**
     * 尝试获取许可。
     *
     * @return false 表示舱壁已满，调用方应立即降级而不是排队
     */
    public boolean tryAcquire() {
        boolean acquired;
        try {
            acquired = waitMillis <= 0
                    ? semaphore.tryAcquire()
                    : semaphore.tryAcquire(waitMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            acquired = false;
        }
        if (acquired) {
            inFlight.incrementAndGet();
        } else {
            rejected.increment();
            log.warn("AI 舱壁已满（{} 个在途），请求直接降级", inFlight.get());
        }
        return acquired;
    }

    /** 释放许可，必须放在 finally 里 */
    public void release() {
        semaphore.release();
        inFlight.decrementAndGet();
    }

    public int active() {
        return inFlight.get();
    }

    public int maxConcurrent() {
        return maxConcurrent;
    }
}
