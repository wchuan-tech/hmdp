-- 余额支付最小闭环
--
-- 1) 用户余额（单位：分）
-- 2) 支付流水表：order_id + direction 唯一，天然保证「一笔订单只扣一次、只退一次」

ALTER TABLE `tb_user`
  ADD COLUMN `balance` bigint NOT NULL DEFAULT '0' COMMENT '账户余额（分）' AFTER `icon`;

-- 演示环境：给已有用户各发 100 元，方便直接体验秒杀支付
UPDATE `tb_user` SET `balance` = 10000;

CREATE TABLE IF NOT EXISTS `tb_pay_record` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `order_id` bigint NOT NULL COMMENT '订单号',
  `user_id` bigint NOT NULL COMMENT '用户 id',
  `amount` bigint NOT NULL COMMENT '金额（分）',
  `direction` tinyint NOT NULL COMMENT '1 支付（扣款） 2 退款（入账）',
  `channel` tinyint NOT NULL DEFAULT '1' COMMENT '支付渠道：1 余额',
  `status` tinyint NOT NULL DEFAULT '1' COMMENT '1 成功 2 失败',
  `create_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_order_direction` (`order_id`,`direction`),
  KEY `idx_user_time` (`user_id`,`create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='支付流水';
