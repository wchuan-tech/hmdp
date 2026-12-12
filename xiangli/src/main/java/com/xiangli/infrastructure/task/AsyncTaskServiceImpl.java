package com.xiangli.infrastructure.task;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.xiangli.infrastructure.task.AsyncTask;
import com.xiangli.infrastructure.task.mapper.AsyncTaskMapper;
import com.xiangli.infrastructure.task.IAsyncTaskService;
import com.xiangli.infrastructure.task.AsyncTaskHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地消息表实现。
 * <p>
 * 三个关键点：
 * <ol>
 *   <li><b>入队与业务同事务</b>：{@code enqueue} 只是往同库插一行，业务回滚它也会回滚；</li>
 *   <li><b>抢占式执行</b>：把 status 从 0 改成 3 的线程才执行，多实例部署也不会重复跑；</li>
 *   <li><b>失败退避</b>：10s / 20s / 40s / 80s / 160s，超过 5 次置为失败终态。</li>
 * </ol>
 */
@Slf4j
@Service
public class AsyncTaskServiceImpl extends ServiceImpl<AsyncTaskMapper, AsyncTask> implements IAsyncTaskService {

    /** 最大重试次数 */
    private static final int MAX_RETRY = 5;
    /** 执行中超过这么多分钟没更新，视为进程挂了，重新排队 */
    private static final int STUCK_MINUTES = 5;

    private final Map<String, AsyncTaskHandler> handlers = new HashMap<>();

    public AsyncTaskServiceImpl(List<AsyncTaskHandler> handlerList) {
        for (AsyncTaskHandler handler : handlerList) {
            handlers.put(handler.type(), handler);
        }
        log.info("异步任务处理器已注册：{}", handlers.keySet());
    }

    @Override
    public boolean enqueue(String type, String bizKey, String payload, Duration delay) {
        AsyncTask task = new AsyncTask()
                .setType(type)
                .setBizKey(bizKey)
                .setPayload(payload == null ? "" : payload)
                .setStatus(AsyncTask.STATUS_WAITING)
                .setRetryCount(0)
                .setExecuteAt(LocalDateTime.now().plus(delay == null ? Duration.ZERO : delay));
        try {
            return save(task);
        } catch (DuplicateKeyException e) {
            // biz_key 唯一索引：同一个业务重复入队直接忽略
            log.debug("异步任务已存在，忽略重复入队：{}", bizKey);
            return false;
        }
    }

    @Override
    public int runDueTasks(int batchSize) {
        recycleStuckTasks();

        List<AsyncTask> due = query()
                .eq("status", AsyncTask.STATUS_WAITING)
                .le("execute_at", LocalDateTime.now())
                .orderByAsc("execute_at")
                .last("LIMIT " + Math.max(1, batchSize))
                .list();
        if (due.isEmpty()) {
            return 0;
        }

        int success = 0;
        for (AsyncTask task : due) {
            // 抢占：只有把状态从「待执行」改成「执行中」成功的线程才执行
            int claimed = baseMapper.update(null, new UpdateWrapper<AsyncTask>()
                    .set("status", AsyncTask.STATUS_RUNNING)
                    .eq("id", task.getId())
                    .eq("status", AsyncTask.STATUS_WAITING));
            if (claimed == 0) {
                continue;
            }

            AsyncTaskHandler handler = handlers.get(task.getType());
            try {
                if (handler == null) {
                    throw new IllegalStateException("未知任务类型：" + task.getType());
                }
                handler.handle(task.getPayload());
                baseMapper.update(null, new UpdateWrapper<AsyncTask>()
                        .set("status", AsyncTask.STATUS_SUCCESS)
                        .eq("id", task.getId()));
                success++;
            } catch (Exception e) {
                onFailure(task, e);
            }
        }
        return success;
    }

    private void onFailure(AsyncTask task, Exception e) {
        int retry = (task.getRetryCount() == null ? 0 : task.getRetryCount()) + 1;
        String error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (error.length() > 250) {
            error = error.substring(0, 250);
        }

        UpdateWrapper<AsyncTask> update = new UpdateWrapper<AsyncTask>()
                .set("retry_count", retry)
                .set("last_error", error)
                .eq("id", task.getId());

        if (retry >= MAX_RETRY) {
            baseMapper.update(null, update.set("status", AsyncTask.STATUS_FAILED));
            log.error("异步任务超过重试上限，置为失败 id={} type={}", task.getId(), task.getType(), e);
        } else {
            long backoff = Math.min(300, 10L << (retry - 1));
            baseMapper.update(null, update
                    .set("status", AsyncTask.STATUS_WAITING)
                    .set("execute_at", LocalDateTime.now().plusSeconds(backoff)));
            log.warn("异步任务执行失败，{} 秒后重试（第 {} 次）id={} type={}：{}",
                    backoff, retry, task.getId(), task.getType(), error);
        }
    }

    /** 回收僵尸任务：执行中但很久没更新的，说明执行它的进程挂了 */
    private void recycleStuckTasks() {
        baseMapper.update(null, new UpdateWrapper<AsyncTask>()
                .set("status", AsyncTask.STATUS_WAITING)
                .eq("status", AsyncTask.STATUS_RUNNING)
                .lt("update_time", LocalDateTime.now().minusMinutes(STUCK_MINUTES)));
    }
}
