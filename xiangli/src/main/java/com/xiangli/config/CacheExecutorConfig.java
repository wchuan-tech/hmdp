package com.xiangli.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 缓存重建线程池。
 * <p>
 * 不用 {@code Executors.newFixedThreadPool(n)} 的原因：它内部是无界队列
 * （{@code LinkedBlockingQueue}，容量 Integer.MAX_VALUE），任务堆积时不会触发拒绝策略，
 * 只会一路涨到 OOM。这里把线程数、队列容量、拒绝策略、线程名全部显式指定。
 * <p>
 * 参数取值依据：重建任务是一次数据库查询，属于短任务，2~4 个线程足够；
 * 队列 100 是排队上限，超过就由调用线程自己执行（CallerRunsPolicy，形成背压），
 * 既不丢任务，也避免队列无限增长。
 */
@Configuration
public class CacheExecutorConfig {

    /** 常驻线程数 */
    private static final int CORE_POOL_SIZE = 2;
    /** 峰值线程数 */
    private static final int MAX_POOL_SIZE = 4;
    /** 等待队列容量，超过后触发拒绝策略 */
    private static final int QUEUE_CAPACITY = 100;
    /** 超过常驻数量的线程空闲多久后回收（秒） */
    private static final int KEEP_ALIVE_SECONDS = 60;
    /** 停机时等待在途任务完成的最长时间（秒） */
    private static final int AWAIT_TERMINATION_SECONDS = 10;

    @Bean(name = "cacheRebuildExecutor")
    public ThreadPoolTaskExecutor cacheRebuildExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(CORE_POOL_SIZE);
        executor.setMaxPoolSize(MAX_POOL_SIZE);
        executor.setQueueCapacity(QUEUE_CAPACITY);
        executor.setKeepAliveSeconds(KEEP_ALIVE_SECONDS);
        executor.setThreadNamePrefix("cache-rebuild-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(AWAIT_TERMINATION_SECONDS);
        return executor;
    }
}
