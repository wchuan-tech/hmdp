-- 分页回归脚本的测试数据（只在本地开发库执行）
-- 用法：
--   "C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe" -uroot -proot xiangli < tools/e2e/seed.sql
-- 清理：
--   DELETE FROM tb_blog_comments WHERE content LIKE 'PAGETEST-%';
-- 说明：
--   - 店铺 10 补 25 条一级评价（分页 size=20，能看到「加载更多评价」）
--   - 笔记 100059 补 25 条一级评论（分页 size=20，能看到「加载更多评论」）
--   - status 必须是 0：评论查询按 status = 0 过滤（历史数据 0/1 混用）

DELETE FROM tb_blog_comments WHERE content LIKE 'PAGETEST-%';

INSERT INTO tb_blog_comments(user_id, blog_id, shop_id, parent_id, answer_id, content, liked, status)
SELECT 2, 0, 10, 0, 0, CONCAT('PAGETEST-分页测试评论-', n), 0, 0
FROM (SELECT 1 n UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5
      UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9 UNION SELECT 10
      UNION SELECT 11 UNION SELECT 12 UNION SELECT 13 UNION SELECT 14 UNION SELECT 15
      UNION SELECT 16 UNION SELECT 17 UNION SELECT 18 UNION SELECT 19 UNION SELECT 20
      UNION SELECT 21 UNION SELECT 22 UNION SELECT 23 UNION SELECT 24 UNION SELECT 25) t;

INSERT INTO tb_blog_comments(user_id, blog_id, shop_id, parent_id, answer_id, content, liked, status)
SELECT 2, 100059, NULL, 0, 0, CONCAT('PAGETEST-BLOG-评论-', n), 0, 0
FROM (SELECT 1 n UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5
      UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9 UNION SELECT 10
      UNION SELECT 11 UNION SELECT 12 UNION SELECT 13 UNION SELECT 14 UNION SELECT 15
      UNION SELECT 16 UNION SELECT 17 UNION SELECT 18 UNION SELECT 19 UNION SELECT 20
      UNION SELECT 21 UNION SELECT 22 UNION SELECT 23 UNION SELECT 24 UNION SELECT 25) t;

-- 订单分页用已有数据（user_id=2 有 19 条订单），无需造数。
-- 登录态：Redis 写入 login:token:e2e-token（脚本会用这个 token 打开页面）。
