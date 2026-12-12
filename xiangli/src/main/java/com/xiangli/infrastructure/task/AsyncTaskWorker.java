package com.xiangli.infrastructure.task;

import com.xiangli.infrastructure.task.IAsyncTaskService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 本地消息表的扫描线程。
 * <p>
 * 每 {@code xiangli.async-task.scan-interval-ms} 毫秒扫一次到期任务。
 * 用 {@link AtomicBoolean} 防止上一轮没跑完就叠加下一轮；
 * 多实例部署时靠数据库的状态抢占保证不重复执行，不依赖这把本地锁。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AsyncTaskWorker {

    private final IAsyncTaskService asyncTaskService;
    private final AtomicBoolean running = new AtomicBoolean(false);

    @Scheduled(fixedDelayString = "${xiangli.async-task.scan-interval-ms:2000}")
    public void scan() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            asyncTaskService.runDueTasks(50);
        } catch (Exception e) {
            log.warn("异步任务扫描异常", e);
        } finally {
            running.set(false);
        }
    }
}
