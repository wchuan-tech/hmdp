package com.xiangli.infrastructure.task;

import com.baomidou.mybatisplus.extension.service.IService;
import com.xiangli.infrastructure.task.AsyncTask;

import java.time.Duration;

/**
 * 本地消息表服务。
 * <p>
 * 提供「入队」和「扫描执行」两个能力：
 * <ul>
 *   <li>入队：业务事务内插入，与业务同库同事务，不会出现「业务成功、消息丢失」；</li>
 *   <li>扫描：后台线程按 executeAt 到期执行，失败指数退避重试，超过上限置失败。</li>
 * </ul>
 */
public interface IAsyncTaskService extends IService<AsyncTask> {

    /**
     * 入队一个异步任务。
     *
     * @param type   任务类型
     * @param bizKey 业务去重键（唯一索引），重复入队会被静默忽略
     * @param payload 任务参数
     * @param delay   延迟多久执行；传 {@link Duration#ZERO} 表示尽快执行
     * @return true 表示本次真的入队了
     */
    boolean enqueue(String type, String bizKey, String payload, Duration delay);

    /**
     * 扫描并执行到期的任务。
     *
     * @param batchSize 单次最多处理多少条
     * @return 本次成功执行的任务数
     */
    int runDueTasks(int batchSize);
}
