-- 已取消和已退款的历史订单不再占用购买资格。其余状态（含已核销、退款中）仍互斥。
-- 同一条 ALTER 原子替换索引，订单主键继续拦截同一条 Stream 消息的重投。
ALTER TABLE `tb_voucher_order`
  DROP INDEX `uk_user_voucher`,
  ADD UNIQUE KEY `uk_user_voucher` (
    `user_id`, `voucher_id`,
    (CASE WHEN `status` IN (4, 6) THEN NULL ELSE 1 END)
  );
