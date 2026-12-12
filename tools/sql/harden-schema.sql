-- ============================================================
-- xiangli 表结构加固
--
-- 内容：
--   1. tb_blog.shop_id 与 tb_shop.id 类型统一为 BIGINT UNSIGNED；
--   2. tb_follow 增加 (user_id, follow_user_id) 唯一约束；
--   3. tb_sign 增加 (user_id, date) 唯一约束；
--   4. 补齐高频查询索引。
--
-- 执行前请先备份；本脚本是一次性迁移，重复执行会报 Duplicate key name。
--
--   mysql -uroot -proot --default-character-set=utf8mb4 xiangli `
--     -e "source tools/sql/harden-schema.sql"
-- ============================================================

SET NAMES utf8mb4;

-- 1. 外键类型对齐：tb_blog.shop_id 原来是 signed bigint，tb_shop.id 是 unsigned
ALTER TABLE tb_blog
    MODIFY COLUMN shop_id BIGINT UNSIGNED NOT NULL,
    ADD INDEX idx_blog_user (user_id),
    ADD INDEX idx_blog_shop (shop_id);

-- 2. 评论按笔记查询、按父评论查询
ALTER TABLE tb_blog_comments
    ADD INDEX idx_comment_blog (blog_id),
    ADD INDEX idx_comment_parent (parent_id);

-- 3. 关注关系唯一 + 粉丝方向查询
ALTER TABLE tb_follow
    ADD UNIQUE KEY uk_user_follow (user_id, follow_user_id),
    ADD INDEX idx_follow_user (follow_user_id);

-- 4. 签到按用户 + 日期唯一
ALTER TABLE tb_sign
    ADD UNIQUE KEY uk_user_date (user_id, date);

-- 5. 优惠券按店铺查询
ALTER TABLE tb_voucher
    ADD INDEX idx_voucher_shop (shop_id);

-- 6. 订单按券查询（唯一键是 user_id,voucher_id，单独 voucher_id 用不上）
ALTER TABLE tb_voucher_order
    ADD INDEX idx_order_voucher (voucher_id);
