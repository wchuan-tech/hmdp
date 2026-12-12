-- ============================================================
-- xiangli 全表主键重编号：所有 id 从 1 开始连续递增
--
-- 处理：
--   tb_shop            81~140    -> 1~60
--   tb_blog            1001~1060 -> 1~60
--   tb_blog_comments   2001~3012 -> 1~192（parent_id/answer_id 同步重映射）
--   tb_user            1~1509(含缺口) -> 1~1505
--   tb_voucher_order   900...001~160 -> 1~160
--   benchmark_run      2~8       -> 1~7
--   benchmark_sql      11~80     -> 1~70
--
-- 已经是 1~N 的表不动：
--   tb_shop_type(1~10)、tb_follow(1~48)、tb_sign(1~304)、tb_voucher(1~20)
--   tb_seckill_voucher 没有 id，只有 voucher_id，保持不变。
--
-- 本脚本会保留映射表 tmp_*，供 PowerShell 更新 Redis 登录 token 后删除。
-- 执行前务必全库备份（tools/renumber-all-ids.ps1 会自动备份）。
-- ============================================================

SET NAMES utf8mb4;

DROP TABLE IF EXISTS tmp_shop_map;
DROP TABLE IF EXISTS tmp_blog_map;
DROP TABLE IF EXISTS tmp_comment_map;
DROP TABLE IF EXISTS tmp_user_map;
DROP TABLE IF EXISTS tmp_order_map;
DROP TABLE IF EXISTS tmp_bench_run_map;
DROP TABLE IF EXISTS tmp_bench_sql_map;

-- ---------- 1. 生成旧 id -> 新 id 映射 ----------
CREATE TABLE tmp_shop_map AS
SELECT id AS old_id, ROW_NUMBER() OVER (ORDER BY id) AS new_id FROM tb_shop;

CREATE TABLE tmp_blog_map AS
SELECT id AS old_id, ROW_NUMBER() OVER (ORDER BY id) AS new_id FROM tb_blog;

CREATE TABLE tmp_comment_map AS
SELECT id AS old_id, ROW_NUMBER() OVER (ORDER BY id) AS new_id FROM tb_blog_comments;

CREATE TABLE tmp_user_map AS
SELECT id AS old_id, ROW_NUMBER() OVER (ORDER BY id) AS new_id FROM tb_user;

CREATE TABLE tmp_order_map AS
SELECT id AS old_id, ROW_NUMBER() OVER (ORDER BY id) AS new_id FROM tb_voucher_order;

CREATE TABLE tmp_bench_run_map AS
SELECT id AS old_id, ROW_NUMBER() OVER (ORDER BY id) AS new_id FROM benchmark_run;

CREATE TABLE tmp_bench_sql_map AS
SELECT id AS old_id, ROW_NUMBER() OVER (ORDER BY id) AS new_id FROM benchmark_sql;

START TRANSACTION;

-- ---------- 2. 先改外键，再改主键 ----------
-- 2.1 店铺引用
UPDATE tb_blog b
JOIN tmp_shop_map m ON b.shop_id = m.old_id
SET b.shop_id = m.new_id;

UPDATE tb_voucher v
JOIN tmp_shop_map m ON v.shop_id = m.old_id
SET v.shop_id = m.new_id;

-- 2.2 笔记引用
UPDATE tb_blog_comments c
JOIN tmp_blog_map m ON c.blog_id = m.old_id
SET c.blog_id = m.new_id;

-- 2.3 评论自引用（parent_id / answer_id，0 表示无）
UPDATE tb_blog_comments c
JOIN tmp_comment_map m ON c.parent_id = m.old_id
SET c.parent_id = m.new_id
WHERE c.parent_id <> 0;

UPDATE tb_blog_comments c
JOIN tmp_comment_map m ON c.answer_id = m.old_id
SET c.answer_id = m.new_id
WHERE c.answer_id <> 0;

-- 2.4 用户引用：先用 +1000000 偏移，避开新 id 与旧 id 的重叠
UPDATE tb_user SET id = id + 1000000;
UPDATE tb_blog SET user_id = user_id + 1000000;
UPDATE tb_blog_comments SET user_id = user_id + 1000000;
UPDATE tb_follow SET user_id = user_id + 1000000, follow_user_id = follow_user_id + 1000000;
UPDATE tb_user_info SET user_id = user_id + 1000000;
UPDATE tb_sign SET user_id = user_id + 1000000;
UPDATE tb_voucher_order SET user_id = user_id + 1000000;

UPDATE tb_user u
JOIN tmp_user_map m ON u.id = m.old_id + 1000000
SET u.id = m.new_id;

UPDATE tb_blog b
JOIN tmp_user_map m ON b.user_id = m.old_id + 1000000
SET b.user_id = m.new_id;

UPDATE tb_blog_comments c
JOIN tmp_user_map m ON c.user_id = m.old_id + 1000000
SET c.user_id = m.new_id;

UPDATE tb_follow f
JOIN tmp_user_map m ON f.user_id = m.old_id + 1000000
SET f.user_id = m.new_id;

UPDATE tb_follow f
JOIN tmp_user_map m ON f.follow_user_id = m.old_id + 1000000
SET f.follow_user_id = m.new_id;

UPDATE tb_user_info ui
JOIN tmp_user_map m ON ui.user_id = m.old_id + 1000000
SET ui.user_id = m.new_id;

UPDATE tb_sign s
JOIN tmp_user_map m ON s.user_id = m.old_id + 1000000
SET s.user_id = m.new_id;

UPDATE tb_voucher_order o
JOIN tmp_user_map m ON o.user_id = m.old_id + 1000000
SET o.user_id = m.new_id;

-- ---------- 3. 主键重编号 ----------
-- 3.1 店铺、笔记、评论、订单的旧 id 都远大于新 id，不会碰撞
UPDATE tb_shop s
JOIN tmp_shop_map m ON s.id = m.old_id
SET s.id = m.new_id;

UPDATE tb_blog b
JOIN tmp_blog_map m ON b.id = m.old_id
SET b.id = m.new_id;

UPDATE tb_blog_comments c
JOIN tmp_comment_map m ON c.id = m.old_id
SET c.id = m.new_id;

UPDATE tb_voucher_order o
JOIN tmp_order_map m ON o.id = m.old_id
SET o.id = m.new_id;

-- 3.2 压测表旧 id 与新 id 有重叠，先偏移再映射
UPDATE benchmark_run SET id = id + 1000;
UPDATE benchmark_run b
JOIN tmp_bench_run_map m ON b.id = m.old_id + 1000
SET b.id = m.new_id;

UPDATE benchmark_sql SET id = id + 1000;
UPDATE benchmark_sql s
JOIN tmp_bench_sql_map m ON s.id = m.old_id + 1000
SET s.id = m.new_id;

COMMIT;

-- ---------- 4. 重置自增起点（此处 DDL 会隐式提交，放在 DML 之后） ----------
ALTER TABLE tb_shop AUTO_INCREMENT = 1;
ALTER TABLE tb_shop_type AUTO_INCREMENT = 1;
ALTER TABLE tb_user AUTO_INCREMENT = 1;
ALTER TABLE tb_blog AUTO_INCREMENT = 1;
ALTER TABLE tb_blog_comments AUTO_INCREMENT = 1;
ALTER TABLE tb_follow AUTO_INCREMENT = 1;
ALTER TABLE tb_sign AUTO_INCREMENT = 1;
ALTER TABLE tb_voucher AUTO_INCREMENT = 1;
ALTER TABLE benchmark_run AUTO_INCREMENT = 1;
ALTER TABLE benchmark_sql AUTO_INCREMENT = 1;

-- 映射表暂时保留，供 PowerShell 更新 Redis login:token 后删除。
