package com.xiangli.config;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 秒杀订单消费线程池。
 * <p>
 * 线程数即消费者数，{@link com.xiangli.infrastructure.mq.VoucherOrderConsumer} 会按这个数量启动消费者。
 * 使用 Spring 托管的线程池，容器关闭时会等待在途消息处理完（而不是像裸 Executors 那样被硬杀）。
 */
@Configuration
@RequiredArgsConstructor
public class SeckillExecutorConfig {

    private final SeckillProperties seckillProperties;

    @Bean(name = "seckillOrderExecutor")
    public ThreadPoolTaskExecutor seckillOrderExecutor() {
        int threads = seckillProperties.getConsumerThreads();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(threads);
        executor.setMaxPoolSize(threads);
        // 任务数在启动时就固定了，不需要排队
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix("seckill-order-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(20);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        return executor;
    }
}
