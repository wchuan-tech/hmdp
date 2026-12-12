package com.xiangli.infrastructure.task;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 本地消息表：可靠异步任务。
 * <p>
 * 业务事务里插入一条记录，后台线程按 {@code executeAt} 扫描执行；
 * 失败按指数退避重试，超过上限置为失败。
 * 既做延迟任务（订单超时取消），也做失败补偿。
 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_async_task")
public class AsyncTask implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 待执行 */
    public static final int STATUS_WAITING = 0;
    /** 执行成功 */
    public static final int STATUS_SUCCESS = 1;
    /** 超过重试次数，失败终态 */
    public static final int STATUS_FAILED = 2;
    /** 执行中（用于多线程/多实例抢占） */
    public static final int STATUS_RUNNING = 3;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /** 任务类型，如 CANCEL_ORDER */
    private String type;

    /** 业务去重键，如 cancel:order:{orderId}，重复入队会被唯一索引拦掉 */
    private String bizKey;

    /** 任务参数（JSON 或纯字符串） */
    private String payload;

    /** 0 待执行 1 成功 2 失败 3 执行中 */
    private Integer status;

    /** 最早执行时间，用于实现延迟消息 */
    private LocalDateTime executeAt;

    /** 已重试次数 */
    private Integer retryCount;

    /** 最近一次失败原因 */
    private String lastError;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
