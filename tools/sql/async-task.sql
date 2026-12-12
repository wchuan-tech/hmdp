-- 本地消息表：承载「可靠异步任务 + 延迟补偿」
--
-- 解决的问题：
--   1. 异步任务（如订单超时取消）需要延迟执行，Redis Stream 没有延迟消息；
--   2. 任务不能丢：应用重启、执行失败都要能重试。
--
-- 用法：业务事务里 insert 一条记录（与业务同库同事务），后台线程按 execute_at 扫描执行。
-- 这就是「本地消息表」模式，也是 RocketMQ 事务消息想解决的问题的手工版。

CREATE TABLE IF NOT EXISTS `tb_async_task` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `type` varchar(32) NOT NULL COMMENT '任务类型，如 CANCEL_ORDER',
  `biz_key` varchar(64) NOT NULL COMMENT '业务去重键，如 cancel:order:{orderId}',
  `payload` varchar(512) NOT NULL DEFAULT '' COMMENT '任务参数（JSON 或纯字符串）',
  `status` tinyint NOT NULL DEFAULT '0' COMMENT '0 待执行 1 成功 2 失败(超过重试) 3 执行中',
  `execute_at` datetime NOT NULL COMMENT '最早执行时间，用于实现延迟消息',
  `retry_count` int NOT NULL DEFAULT '0' COMMENT '已重试次数',
  `last_error` varchar(255) DEFAULT NULL COMMENT '最近一次失败原因',
  `create_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_biz_key` (`biz_key`),
  KEY `idx_status_exec` (`status`,`execute_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='本地消息表：可靠异步任务';
