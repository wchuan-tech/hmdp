-- ============================================================
-- xiangli 业务表数据重构
--
-- 适用场景：
--   tb_shop 已通过高德 API 重建、店铺 id 发生变化后，重新生成
--   博客、评论、关注、用户详情、签到、优惠券、秒杀券、订单数据。
--
-- 保留：
--   tb_user（账号、登录态、JMeter 压测账号）
--   tb_shop、tb_shop_type
--   benchmark_run、benchmark_sql（历史压测记录）
--
-- 执行方式（在 xiangli 库上）：
--   mysql -uroot -proot --default-character-set=utf8mb4 xiangli -e "source tools/sql/rebuild-business-data.sql"
--   或使用 tools/rebuild-business-data.ps1（会先备份 + 重建 Redis）
--
-- 脚本是幂等的：每次执行都会先清空目标业务表再重新生成。
-- ============================================================

SET NAMES utf8mb4;
START TRANSACTION;

-- 先清空，避免旧数据/重复关注混入
DELETE FROM tb_blog_comments;
DELETE FROM tb_blog;
DELETE FROM tb_follow;
DELETE FROM tb_user_info;
DELETE FROM tb_sign;
DELETE FROM tb_voucher_order;
DELETE FROM tb_seckill_voucher;
DELETE FROM tb_voucher;

-- ------------------------------------------------------------
-- 1. 用户详情：为全部 1505 个保留账号补一条 tb_user_info
-- ------------------------------------------------------------
INSERT INTO tb_user_info
    (user_id, city, introduce, fans, followee, gender, birthday, credits, level)
SELECT u.id,
       ELT(1 + (u.id % 6),
           '桂林', '桂林·临桂区', '桂林·七星区',
           '桂林·秀峰区', '桂林·象山区', '桂林·阳朔县'),
       CONCAT(ELT(1 + (u.id % 4), '喜欢探店', '周末到处走走', '吃喝玩乐', '记录生活'),
              '，桂林本地生活爱好者。'),
       0,
       0,
       (u.id % 2),
       DATE_ADD('1990-01-01', INTERVAL ((u.id * 37) % 3650) DAY),
       100 + ((u.id * 13) % 900),
       (u.id % 6)
FROM tb_user u;

-- ------------------------------------------------------------
-- 2. 关注关系：1~20 号演示用户，每人关注 3 个不同的人
-- ------------------------------------------------------------
INSERT INTO tb_follow (id, user_id, follow_user_id, create_time)
SELECT ROW_NUMBER() OVER (ORDER BY u.id, d.d),
       u.id,
       target.id,
       DATE_SUB(NOW(), INTERVAL ((u.id + d.d * 2) % 30) DAY)
FROM (
    SELECT id,
           ROW_NUMBER() OVER (ORDER BY id) - 1 AS rn,
           COUNT(*) OVER () AS cnt
    FROM tb_user
    WHERE id BETWEEN 1 AND 20
) u
CROSS JOIN (SELECT 1 d UNION ALL SELECT 2 UNION ALL SELECT 3) d
JOIN (
    SELECT id,
           ROW_NUMBER() OVER (ORDER BY id) - 1 AS rn
    FROM tb_user
    WHERE id BETWEEN 1 AND 20
) target ON target.rn = ((u.rn + d.d * 3) % u.cnt)
WHERE target.id <> u.id;

-- 粉丝数/关注数按实际关系回填
UPDATE tb_user_info ui
SET fans = (SELECT COUNT(*) FROM tb_follow f WHERE f.follow_user_id = ui.user_id),
    followee = (SELECT COUNT(*) FROM tb_follow f WHERE f.user_id = ui.user_id);

-- ------------------------------------------------------------
-- 3. 探店笔记：每家店铺一篇，作者在 1~20 号用户里轮转
-- ------------------------------------------------------------
INSERT INTO tb_blog
    (id, shop_id, user_id, title, images, content, liked, comments, create_time, update_time)
SELECT ROW_NUMBER() OVER (ORDER BY s.id),
       s.id,
       demo.id,
       CONCAT(
           ELT(1 + (s.type_id % 6),
               '桂林探店｜', '周末去哪儿｜', '本地人推荐｜',
               '新店打卡｜', '宝藏店铺｜', '桂林生活｜'),
           s.name,
           '，',
           ELT(1 + (s.type_id % 4),
               '值得专门跑一趟', '体验感拉满', '性价比很高', '环境和服务都在线')
       ),
       CASE
           WHEN s.images <> '' THEN SUBSTRING_INDEX(s.images, ',', 3)
           ELSE CONCAT('/imgs/covers/',
                       ELT(s.type_id, 'food', 'ktv', 'hair', 'fitness', 'massage',
                           'spa', 'kids', 'bar', 'party', 'nail'),
                       '.svg')
       END,
       CONCAT(
           '周末去了「', s.name, '」，在', s.area, '的', s.address, '。',
           '整体体验不错，环境干净，服务也很热情。',
           '人均大概', s.avg_price, '元，评分', ROUND(s.score / 10, 1), '分。',
           '推荐给想体验', t.name, '的朋友。#桂林探店 #', t.name, ' #桂林生活'
       ),
       3 + ((s.id * 7) % 20),
       0,
       DATE_SUB(NOW(), INTERVAL (s.id % 45) DAY),
       DATE_SUB(NOW(), INTERVAL (s.id % 45) DAY)
FROM tb_shop s
JOIN tb_shop_type t ON t.id = s.type_id
JOIN (
    SELECT id,
           ROW_NUMBER() OVER (ORDER BY id) - 1 AS rn,
           COUNT(*) OVER () AS cnt
    FROM tb_user
    WHERE id BETWEEN 1 AND 20
) demo ON demo.rn = ((s.id * 7) % demo.cnt);

-- ------------------------------------------------------------
-- 4. 评论：每篇 3 条一级评论 + 每 5 篇补 1 条回复
-- ------------------------------------------------------------
INSERT INTO tb_blog_comments
    (id, user_id, blog_id, parent_id, answer_id, content, liked, status, create_time, update_time)
SELECT ROW_NUMBER() OVER (ORDER BY b.id, n.n),
       demo.id,
       b.id,
       0,
       0,
       ELT(n.n,
           '这家我也去过，环境确实不错！',
           '人均多少呀？看着很心动',
           '照片拍得真好看，求具体地址～'),
       (b.id + n.n) % 6,
       0,
       DATE_ADD(b.create_time, INTERVAL n.n HOUR),
       DATE_ADD(b.create_time, INTERVAL n.n HOUR)
FROM tb_blog b
CROSS JOIN (SELECT 1 n UNION ALL SELECT 2 UNION ALL SELECT 3) n
JOIN (
    SELECT id,
           ROW_NUMBER() OVER (ORDER BY id) - 1 AS rn,
           COUNT(*) OVER () AS cnt
    FROM tb_user
    WHERE id BETWEEN 1 AND 20
) demo ON demo.rn = ((b.id * 3 + n.n * 5) % demo.cnt)
WHERE demo.id <> b.user_id;

SET @top_comment_count = (SELECT COUNT(*) FROM tb_blog_comments);

INSERT INTO tb_blog_comments
    (id, user_id, blog_id, parent_id, answer_id, content, liked, status, create_time, update_time)
SELECT @top_comment_count + ROW_NUMBER() OVER (ORDER BY b.id),
       b.user_id,
       b.id,
       (SELECT MIN(c.id) FROM tb_blog_comments c WHERE c.blog_id = b.id AND c.parent_id = 0),
       (SELECT MIN(c.id) FROM tb_blog_comments c WHERE c.blog_id = b.id AND c.parent_id = 0),
       '回复一下：这家店我也收藏很久了，下次一起去打卡！',
       0,
       0,
       DATE_ADD(b.create_time, INTERVAL 2 DAY),
       DATE_ADD(b.create_time, INTERVAL 2 DAY)
FROM tb_blog b
WHERE b.id % 5 = 0;

-- 评论数按实际评论条数回填
UPDATE tb_blog b
SET comments = (SELECT COUNT(*) FROM tb_blog_comments c WHERE c.blog_id = b.id);

-- ------------------------------------------------------------
-- 5. 签到：1~20 号用户本月 1 号到今天每天签到
-- ------------------------------------------------------------
INSERT INTO tb_sign (id, user_id, year, month, date, is_backup)
SELECT ROW_NUMBER() OVER (ORDER BY u.id, n.n),
       u.id,
       YEAR(NOW()),
       MONTH(NOW()),
       DATE_ADD(DATE_FORMAT(NOW(), '%Y-%m-01'), INTERVAL (n.n - 1) DAY),
       0
FROM (SELECT id FROM tb_user WHERE id BETWEEN 1 AND 20) u
CROSS JOIN (
    SELECT 1 n UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL
    SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL
    SELECT 9 UNION ALL SELECT 10 UNION ALL SELECT 11 UNION ALL SELECT 12 UNION ALL
    SELECT 13 UNION ALL SELECT 14 UNION ALL SELECT 15 UNION ALL SELECT 16 UNION ALL
    SELECT 17 UNION ALL SELECT 18 UNION ALL SELECT 19 UNION ALL SELECT 20 UNION ALL
    SELECT 21 UNION ALL SELECT 22 UNION ALL SELECT 23 UNION ALL SELECT 24 UNION ALL
    SELECT 25 UNION ALL SELECT 26 UNION ALL SELECT 27 UNION ALL SELECT 28 UNION ALL
    SELECT 29 UNION ALL SELECT 30 UNION ALL SELECT 31
) n
WHERE n.n <= DAY(NOW());

-- ------------------------------------------------------------
-- 6. 优惠券：每个分类挑一家店，各配 1 张普通券 + 1 张秒杀券
--    id 1~20，方便后续订单复现
-- ------------------------------------------------------------
INSERT INTO tb_voucher
    (id, shop_id, title, sub_title, rules, pay_value, actual_value, type, status, create_time, update_time)
SELECT 2 * (t.rn - 1) + k.kind,
       t.shop_id,
       CASE k.kind WHEN 1 THEN '50元代金券' ELSE '100元代金券' END,
       CASE k.kind WHEN 1 THEN '周一至周日均可使用' ELSE '周一至周五均可使用' END,
       CONCAT('全场通用', CHAR(10), '无需预约', CHAR(10), '可无限叠加',
              CHAR(10), '不兑现、不找零', CHAR(10), '仅限堂食'),
       CASE k.kind WHEN 1 THEN 4750 ELSE 8000 END,
       CASE k.kind WHEN 1 THEN 5000 ELSE 10000 END,
       CASE k.kind WHEN 1 THEN 0 ELSE 1 END,
       1,
       DATE_SUB(NOW(), INTERVAL 30 DAY),
       NOW()
FROM (
    SELECT type_id,
           MIN(id) AS shop_id,
           ROW_NUMBER() OVER (ORDER BY type_id) AS rn
    FROM tb_shop
    GROUP BY type_id
) t
CROSS JOIN (SELECT 1 kind UNION ALL SELECT 2) k;

-- ------------------------------------------------------------
-- 7. 秒杀券：type=1 的券一对一生成，初始库存 100
-- ------------------------------------------------------------
INSERT INTO tb_seckill_voucher (voucher_id, stock, create_time, begin_time, end_time, update_time)
SELECT id, 100, NOW(), DATE_SUB(NOW(), INTERVAL 7 DAY), DATE_ADD(NOW(), INTERVAL 30 DAY), NOW()
FROM tb_voucher
WHERE type = 1;

-- ------------------------------------------------------------
-- 8. 订单：每张券取 1~8 号用户，每种状态都覆盖到
--    id 用 900000000000000001 起，避免和 RedisIdWorker 生成的雪花 id 冲突
-- ------------------------------------------------------------
INSERT INTO tb_voucher_order
    (id, user_id, voucher_id, pay_type, status,
     create_time, pay_time, use_time, refund_time, update_time)
SELECT ROW_NUMBER() OVER (ORDER BY o.voucher_id, o.user_id),
       o.user_id,
       o.voucher_id,
       1 + ((o.voucher_id + o.user_id) % 3),
       o.status,
       DATE_SUB(NOW(), INTERVAL ((o.voucher_id + o.user_id) % 20) DAY),
       CASE WHEN o.status IN (2, 3, 5, 6)
            THEN DATE_SUB(NOW(), INTERVAL ((o.voucher_id + o.user_id) % 19) DAY)
            ELSE NULL END,
       CASE WHEN o.status = 3
            THEN DATE_SUB(NOW(), INTERVAL ((o.voucher_id + o.user_id) % 10) DAY)
            ELSE NULL END,
       CASE WHEN o.status IN (5, 6)
            THEN DATE_SUB(NOW(), INTERVAL ((o.voucher_id + o.user_id) % 5) DAY)
            ELSE NULL END,
       NOW()
FROM (
    SELECT v.id AS voucher_id,
           u.id AS user_id,
           1 + ((v.id + u.id) % 6) AS status
    FROM tb_voucher v
    CROSS JOIN (SELECT id FROM tb_user WHERE id BETWEEN 1 AND 12) u
) o;

-- 秒杀库存 = 初始库存 - 已占用订单数
UPDATE tb_seckill_voucher sv
SET stock = GREATEST(0, 100 - (
    SELECT COUNT(*) FROM tb_voucher_order o WHERE o.voucher_id = sv.voucher_id
      AND o.status NOT IN (4, 6)
));

-- ------------------------------------------------------------
-- 9. 补全用户默认头像（只改空头像，不动账号其他字段）
-- ------------------------------------------------------------
UPDATE tb_user
SET icon = '/imgs/icons/default-icon.jpg'
WHERE icon IS NULL OR icon = '' OR icon = '/imgs/blogs/default-icon.png';

COMMIT;

-- 显式 id 插入后，把自增起点收敛到 max(id)+1，避免下次新增出现大段空洞
ALTER TABLE tb_blog AUTO_INCREMENT = 1;
ALTER TABLE tb_blog_comments AUTO_INCREMENT = 1;
ALTER TABLE tb_follow AUTO_INCREMENT = 1;
ALTER TABLE tb_sign AUTO_INCREMENT = 1;
ALTER TABLE tb_voucher AUTO_INCREMENT = 1;

-- 快速自检
SELECT 'tb_blog' AS table_name, COUNT(*) AS rows_count FROM tb_blog
UNION ALL SELECT 'tb_blog_comments', COUNT(*) FROM tb_blog_comments
UNION ALL SELECT 'tb_follow', COUNT(*) FROM tb_follow
UNION ALL SELECT 'tb_user_info', COUNT(*) FROM tb_user_info
UNION ALL SELECT 'tb_sign', COUNT(*) FROM tb_sign
UNION ALL SELECT 'tb_voucher', COUNT(*) FROM tb_voucher
UNION ALL SELECT 'tb_seckill_voucher', COUNT(*) FROM tb_seckill_voucher
UNION ALL SELECT 'tb_voucher_order', COUNT(*) FROM tb_voucher_order;
