package com.xiangli.infrastructure.task;

/**
 * 异步任务处理器。
 * <p>
 * 每种任务类型一个实现，Spring 启动时按 {@link #type()} 注册到
 * {@link com.xiangli.infrastructure.task.IAsyncTaskService}，由后台扫描线程分派。
 * <p>
 * 实现要求：
 * <ul>
 *   <li><b>幂等</b>——任务可能被重试，重复执行不能产生副作用；</li>
 *   <li>抛出异常表示失败，交给调用方决定是否重试；正常返回即视为成功。</li>
 * </ul>
 */
public interface AsyncTaskHandler {

    /** 任务类型，与 {@code tb_async_task.type} 对应 */
    String type();

    /**
     * 执行任务。
     *
     * @param payload 入队时写入的参数字符串
     * @throws Exception 执行失败，调用方会按退避策略重试
     */
    void handle(String payload) throws Exception;
}
