package com.xiangli.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 笔记推送给粉丝的线程池。
 * <p>
 * 发布笔记时要把新笔记推进每个粉丝的收件箱（ZSet），粉丝可能有几十万，
 * 同步做就是「一条笔记几十万次 Redis 往返」。这里拆成独立线程池：
 * 请求线程只落库 + 投递任务，推送在后台分批完成。
 * <p>
 * 队列满时用 {@link ThreadPoolExecutor.CallerRunsPolicy}——宁可让发布接口慢一点，
 * 也不要把推送任务丢掉（否则粉丝永远收不到这条笔记）。
 */
@Configuration
public class FeedPushConfig {

    @Bean(name = "feedPushExecutor")
    public ThreadPoolTaskExecutor feedPushExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("feed-push-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        return executor;
    }
}
