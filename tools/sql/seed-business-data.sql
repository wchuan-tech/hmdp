-- ============================================================
-- xiangli 批量造数脚本（幂等 · 可调量级）
--
-- 目的：把业务表灌到「能暴露性能问题」的量级，用于压测与索引验证。
--       默认参数对应 120 万行业务数据（与 docs/data-scale-up.md 一致）。
--
-- 安全性：
--   * 只清空并重建下列表：tb_user(仅 id > @REAL_USER_MAX)、tb_user_info、
--     tb_blog、tb_blog_comments、tb_follow、tb_sign、tb_voucher_order
--   * 不动 tb_shop / tb_shop_type / tb_voucher / tb_seckill_voucher
--   * 执行前请先备份：mysqldump xiangli tb_blog tb_blog_comments ...
--
-- 执行（推荐 stdin 方式，退出码可靠）：
--   bash / cmd:
--     mysql -uroot -p --default-character-set=utf8mb4 xiangli < tools/sql/seed-business-data.sql
--   PowerShell:
--     Get-Content tools/sql/seed-business-data.sql -Raw |
--       & "C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe" -uroot -p xiangli
--
--   自定义量级：把 SET 写在文件内容之前一起送进去（同一会话内变量生效）
--
--   注意：用 mysql -e "source xxx.sql" 也能执行，但客户端会返回退出码 1（内容正常），
--         不利于 CI 判断，所以统一用 stdin。
--
-- 执行后注意：
--   * Redis 里的登录态、秒杀库存、已购集合都要重置（见 tools/sql/../jmeter/reset.ps1）
--   * seed_seq 只是数字表，造完可 DROP（默认 100 万行约 70 MB）
-- ============================================================

SET NAMES utf8mb4;

-- ---------- 量级参数 ----------
SET @USER_COUNT    := COALESCE(@USER_COUNT,    100000);   -- 造的用户数
SET @BLOG_COUNT    := COALESCE(@BLOG_COUNT,    100000);   -- 造的笔记数（id 从 1 连续）
SET @COMMENT_COUNT := COALESCE(@COMMENT_COUNT, 300000);   -- 评论数
SET @FOLLOW_COUNT  := COALESCE(@FOLLOW_COUNT,  150000);   -- 关注关系数
SET @SIGN_COUNT    := COALESCE(@SIGN_COUNT,    200000);   -- 签到记录数
SET @ORDER_COUNT   := COALESCE(@ORDER_COUNT,   200000);   -- 订单数
SET @REAL_USER_MAX := COALESCE(@REAL_USER_MAX, 1505);     -- 该 id 及以下视为真实用户，保留
SET @HOT_BLOGS     := LEAST(2000, @BLOG_COUNT);           -- 评论集中在这些「热门笔记」上（幂律近似）

-- 造数用户 id 起点：紧跟真实用户之后
SET @USER_BASE := @REAL_USER_MAX + 1;

-- ---------- 0. 数字表 ----------
CREATE TABLE IF NOT EXISTS `seed_seq` (
  `n` int unsigned NOT NULL,
  PRIMARY KEY (`n`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='造数用数字表 1..1000000';

-- 只在空表时填充：6 个 0~9 的笛卡尔积 = 100 万行。
-- 不用递归 CTE，避免 cte_max_recursion_depth 限制；表已满时 WHERE 直接过滤掉，不会产生重复键告警。
SET @have := (SELECT COUNT(*) FROM seed_seq);

INSERT IGNORE INTO seed_seq (n)
SELECT d0.n + d1.n*10 + d2.n*100 + d3.n*1000 + d4.n*10000 + d5.n*100000 + 1
FROM
  (SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
   UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) d0,
  (SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
   UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) d1,
  (SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
   UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) d2,
  (SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
   UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) d3,
  (SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
   UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) d4,
  (SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
   UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) d5
WHERE @have = 0;

-- ---------- 1. 清空（幂等）----------
DELETE FROM tb_voucher_order;
DELETE FROM tb_blog_comments;
DELETE FROM tb_blog;
DELETE FROM tb_follow;
DELETE FROM tb_sign;
DELETE FROM tb_user_info WHERE user_id > @REAL_USER_MAX;
DELETE FROM tb_user WHERE id > @REAL_USER_MAX;

-- ---------- 2. 用户 ----------
-- 手机号：137 + 8 位序号（11 位，满足 uniqiue(phone)）
INSERT INTO tb_user (id, phone, nick_name, icon, balance, create_time, update_time)
SELECT @USER_BASE + s.n - 1,
       CONCAT('137', LPAD(s.n, 8, '0')),
       CONCAT('seeduser', s.n),
       '',
       10000,
       DATE_SUB(NOW(), INTERVAL (s.n % 400) DAY),
       NOW()
FROM seed_seq s
WHERE s.n <= @USER_COUNT;

INSERT INTO tb_user_info (user_id, city, introduce, fans, followee, gender, credits, level, create_time, update_time)
SELECT @USER_BASE + s.n - 1,
       ELT(1 + (s.n % 5), '桂林', '南宁', '柳州', '阳朔', '北海'),
       CONCAT('这是造数用户 ', s.n),
       0,
       0,
       (s.n % 2),
       (s.n * 7) % 1000,
       (s.n % 5),
       DATE_SUB(NOW(), INTERVAL (s.n % 400) DAY),
       NOW()
FROM seed_seq s
WHERE s.n <= @USER_COUNT;

-- ---------- 3. 笔记 ----------
-- 每家店铺均匀铺开；作者在造数用户里轮转；时间铺满 400 天（对应冷热分层）
INSERT INTO tb_blog (id, shop_id, user_id, title, images, content, liked, comments, create_time, update_time)
SELECT s.n,
       sp.id,
       @USER_BASE + (s.n % @USER_COUNT),
       CONCAT(
           ELT(1 + (s.n % 6), '探店｜', '周末去哪儿｜', '本地人推荐｜', '新店打卡｜', '宝藏店铺｜', '随手拍｜'),
           sp.name,
           ELT(1 + (s.n % 4), '，值得再来', '，性价比很高', '，环境不错', '，适合朋友聚会')
       ),
       '',
       CONCAT('第 ', s.n, ' 篇造数笔记：', sp.name, '。',
              ELT(1 + (s.n % 5), '菜品新鲜，服务周到。', '排队有点久，味道还行。', '环境安静，适合聊天。', '价格实惠，分量足。', '停车不太方便。')),
       (s.n * 37) % 500,
       0,
       DATE_SUB(NOW(), INTERVAL (s.n % 400) DAY),
       NOW()
FROM seed_seq s
JOIN (SELECT id, name, ROW_NUMBER() OVER (ORDER BY id) - 1 AS rn, COUNT(*) OVER () AS cnt FROM tb_shop) sp
     ON sp.rn = (s.n % sp.cnt)
WHERE s.n <= @BLOG_COUNT;

-- ---------- 4. 评论 ----------
-- 故意做成「幂律」：评论只落在前 @HOT_BLOGS 篇笔记上，
-- 这样既能压出热点行锁，也符合真实数据的长尾特征。
INSERT INTO tb_blog_comments (id, user_id, blog_id, shop_id, parent_id, answer_id, content, liked, status, create_time, update_time)
SELECT s.n,
       @USER_BASE + ((s.n * 13) % @USER_COUNT),
       1 + (s.n % @HOT_BLOGS),
       b.shop_id,
       0,
       0,
       CONCAT(ELT(1 + (s.n % 5), '味道不错', '环境很好', '服务一般', '性价比高', '还会再来'),
              '，', ELT(1 + (s.n % 4), '下次还来。', '推荐给朋友。', '就是有点吵。', '分量可以再足点。')),
       (s.n * 7) % 50,
       0,
       DATE_SUB(NOW(), INTERVAL (s.n % 400) DAY),
       NOW()
FROM seed_seq s
JOIN tb_blog b ON b.id = 1 + (s.n % @HOT_BLOGS)
WHERE s.n <= @COMMENT_COUNT;

-- ---------- 5. 关注关系 ----------
-- 每个用户关注后面几个（环形），保证 (user_id, follow_user_id) 不重复。
-- 注意：MySQL 的 LIMIT 不接受用户变量，所以先算出行号再过滤。
INSERT INTO tb_follow (id, user_id, follow_user_id, create_time)
SELECT x.rn, x.uid, x.tid, x.ctime
FROM (
    SELECT ROW_NUMBER() OVER (ORDER BY u.rn, k.off) AS rn,
           @USER_BASE + u.rn AS uid,
           @USER_BASE + ((u.rn + k.off) % @USER_COUNT) AS tid,
           DATE_SUB(NOW(), INTERVAL ((u.rn + k.off * 7) % 400) DAY) AS ctime
    FROM (SELECT ROW_NUMBER() OVER (ORDER BY n) - 1 AS rn FROM seed_seq WHERE n <= @USER_COUNT) u
    CROSS JOIN (SELECT 1 AS off UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4) k
    WHERE (u.rn + k.off) % @USER_COUNT <> u.rn
) x
WHERE x.rn <= @FOLLOW_COUNT;

-- ---------- 6. 签到 ----------
-- 只造「本月」的记录：连续签到统计只读当月，跨月数据没意义还占空间
INSERT IGNORE INTO tb_sign (id, user_id, year, month, date, is_backup)
SELECT s.n,
       @USER_BASE + (s.n % @USER_COUNT),
       YEAR(CURDATE()),
       MONTH(CURDATE()),
       DATE_ADD(DATE_FORMAT(CURDATE(), '%Y-%m-01'), INTERVAL ((s.n DIV @USER_COUNT) % 28) DAY),
       0
FROM seed_seq s
WHERE s.n <= @SIGN_COUNT;

-- ---------- 7. 订单 ----------
-- 关联到已有的秒杀券上；(user_id, voucher_id) 由 n 的「商/余」分解保证唯一。
-- pay_time 与 create_time 一致 —— 修正早期造数里「已支付但 pay_time 为 NULL」的问题。
-- 没有券时跳过（避免 DIV 0）
SET @VOUCHER_N := (SELECT COUNT(*) FROM tb_voucher);
SET @VOUCHER_SAFE := IF(@VOUCHER_N > 0, @VOUCHER_N, 1);

INSERT INTO tb_voucher_order (id, user_id, voucher_id, pay_type, status, create_time, pay_time, update_time)
SELECT 900000000000000000 + s.n,
       @USER_BASE + ((s.n DIV @VOUCHER_SAFE) % @USER_COUNT),
       v.id,
       1,
       2,
       DATE_SUB(NOW(), INTERVAL (s.n % 400) DAY),
       DATE_SUB(NOW(), INTERVAL (s.n % 400) DAY),
       NOW()
FROM seed_seq s
JOIN (SELECT id, ROW_NUMBER() OVER (ORDER BY id) - 1 AS rn FROM tb_voucher) v
     ON v.rn = (s.n % @VOUCHER_SAFE)
WHERE @VOUCHER_N > 0
  AND s.n <= @ORDER_COUNT;

-- ---------- 8. 回填计数 ----------
-- 计数必须和明细对得上，否则列表页显示的数字会误导排查
UPDATE tb_blog b
SET b.comments = (SELECT COUNT(*) FROM tb_blog_comments c WHERE c.blog_id = b.id AND c.status = 0);

UPDATE tb_shop s
SET s.comments = (SELECT COUNT(*) FROM tb_blog_comments c WHERE c.shop_id = s.id AND c.status = 0);

UPDATE tb_user_info ui
SET ui.fans = (SELECT COUNT(*) FROM tb_follow f WHERE f.follow_user_id = ui.user_id),
    ui.followee = (SELECT COUNT(*) FROM tb_follow f WHERE f.user_id = ui.user_id);

-- ---------- 9. 结果 ----------
SELECT 'tb_user' AS tbl, COUNT(*) AS rows_ FROM tb_user
UNION ALL SELECT 'tb_user_info', COUNT(*) FROM tb_user_info
UNION ALL SELECT 'tb_blog', COUNT(*) FROM tb_blog
UNION ALL SELECT 'tb_blog_comments', COUNT(*) FROM tb_blog_comments
UNION ALL SELECT 'tb_follow', COUNT(*) FROM tb_follow
UNION ALL SELECT 'tb_sign', COUNT(*) FROM tb_sign
UNION ALL SELECT 'tb_voucher_order', COUNT(*) FROM tb_voucher_order;

-- 造完可执行：DROP TABLE seed_seq;
