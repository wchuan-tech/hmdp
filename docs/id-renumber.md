# 全表主键重编号（统一从 1 开始）

> 最后核对：2026-12-13

## 1. 目标

把 xiangli 库中所有带 `id` 的表改成从 **1 开始连续递增**，并同步修正所有外键、
自引用、Redis 索引和登录态，保证数据仍然可用。

## 2. 重编号结果

| 表 | 旧 id | 新 id | 行数 |
| --- | --- | --- | --- |
| `tb_shop` | 81 ~ 140 | 1 ~ 60 | 60 |
| `tb_shop_type` | 1 ~ 10 | 不变 | 10 |
| `tb_user` | 1 ~ 1509（有缺口） | 1 ~ 1505 | 1505 |
| `tb_blog` | 1001 ~ 1060 | 1 ~ 60 | 60 |
| `tb_blog_comments` | 2001 ~ 3012 | 1 ~ 192 | 192 |
| `tb_follow` | 1 ~ 48 | 不变 | 48 |
| `tb_sign` | 1 ~ 304 | 不变 | 304 |
| `tb_voucher` | 1 ~ 20 | 不变 | 20 |
| `tb_voucher_order` | 900000000000000001 ~ 160 | 1 ~ 160 | 160 |
| `benchmark_run` | 2 ~ 8 | 1 ~ 7 | 7 |
| `benchmark_sql` | 11 ~ 80 | 1 ~ 70 | 70 |

`tb_seckill_voucher` 没有自己的 `id`，只有 `voucher_id`，因此保持不变。

重编号后各表自增起点：

```text
tb_shop 61、tb_shop_type 11、tb_user 1506、tb_blog 61、tb_blog_comments 193、
tb_follow 49、tb_sign 305、tb_voucher 21、benchmark_run 8、benchmark_sql 71
```

## 3. 引用关系处理

- `tb_blog.shop_id`、`tb_voucher.shop_id` 按店铺映射改写；
- `tb_blog_comments.blog_id` 按笔记映射改写；
- `tb_blog_comments.parent_id/answer_id` 按评论映射改写，`0` 保持 `0`；
- `tb_blog.user_id`、`tb_blog_comments.user_id`、`tb_follow.user_id/follow_user_id`、
  `tb_user_info.user_id`、`tb_sign.user_id`、`tb_voucher_order.user_id` 按用户映射改写；
- 用户 id 采用「先 +1000000 偏移、再映射」的方式，避免新 id 与旧 id 在更新过程中撞主键；
- `benchmark_run`、`benchmark_sql` 的旧 id 与新 id 有重叠，也采用偏移后映射；
- `benchmark_*` 的 `run_id` 是字符串业务标识，不参与重编号，保持原值。

## 4. Redis 同步

| Key | 处理 |
| --- | --- |
| `login:token:*` | 读取 Hash 里的旧 `id`，按映射改写；头像路径同步为有效默认头像 |
| `shop:geo:*` | 清空后按新 `tb_shop.id` 重建 |
| `blog:liked:*` | 清空后按新 `tb_blog.id` 重建，成员使用新用户 id |
| `follows:*` | 清空后按新用户 id 重建 |
| `feed:*` | 清空后按新用户 id / 笔记 id 重建 |
| `sign:*` | 清空后按新用户 id 重建 |
| `seckill:stock:*` / `seckill:order:*` | 清空后按新用户 id 重建 |
| `cache:shop:*` | 清空，避免旧 shop id 缓存命中 |
| `stream.orders` | 历史消息保留；已消费且 lag=0，不影响新订单 |

## 5. 执行方式

```powershell
# 全量执行：全库备份 -> 重编号 SQL -> 更新 token -> 重建 Redis -> 清理映射表
pwsh -File tools\renumber-all-ids.ps1

# 跳过备份
pwsh -File tools\renumber-all-ids.ps1 -SkipBackup

# 只改数据库，不同步 Redis（不推荐）
pwsh -File tools\renumber-all-ids.ps1 -SkipRedis
```

涉及文件：

- [tools/renumber-all-ids.ps1](../tools/renumber-all-ids.ps1)
- [tools/sql/renumber-all-ids.sql](../tools/sql/renumber-all-ids.sql)
- [tools/rebuild-business-data.ps1](../tools/rebuild-business-data.ps1)（`-SkipDb` 复用其 Redis 重建逻辑）

## 6. 验证

```sql
-- 每张表都应是 min=1、max=count
SELECT 'tb_shop', MIN(id), MAX(id), COUNT(*) FROM tb_shop
UNION ALL SELECT 'tb_user', MIN(id), MAX(id), COUNT(*) FROM tb_user
UNION ALL SELECT 'tb_blog', MIN(id), MAX(id), COUNT(*) FROM tb_blog
UNION ALL SELECT 'tb_blog_comments', MIN(id), MAX(id), COUNT(*) FROM tb_blog_comments
UNION ALL SELECT 'tb_voucher_order', MIN(id), MAX(id), COUNT(*) FROM tb_voucher_order;

-- 悬空引用应为 0
SELECT COUNT(*) FROM tb_blog b
LEFT JOIN tb_shop s ON s.id = b.shop_id
LEFT JOIN tb_user u ON u.id = b.user_id
WHERE s.id IS NULL OR u.id IS NULL;

SELECT COUNT(*) FROM tb_blog_comments c
LEFT JOIN tb_blog_comments p ON p.id = c.parent_id
WHERE c.parent_id <> 0 AND p.id IS NULL;
```

接口验证（新 id）：

```powershell
Invoke-RestMethod 'http://127.0.0.1:8081/shop/1'
Invoke-RestMethod 'http://127.0.0.1:8081/blog/hot?current=1'
Invoke-RestMethod 'http://127.0.0.1:8081/voucher/list/1'
```

Redis 验证：

```powershell
redis-cli zcard shop:geo:1      # 6
redis-cli zcard blog:liked:1    # 等于 tb_blog.liked
redis-cli scard follows:1       # 3
redis-cli zcard feed:1          # 11
redis-cli bitfield sign:1:202611 get u19 0
```

## 7. 回滚

执行前已全库备份到：

```text
temp/before_renumber_<时间戳>.sql
```

回滚：

```powershell
mysql -uroot -proot --default-character-set=utf8mb4 xiangli `
  -e "source temp/before_renumber_<时间戳>.sql"
```

备份是完整 `mysqldump`（含建表与数据），可以直接恢复整个库。

## 8. 注意事项

- 旧 id 已不存在，例如 `/shop/81`、`/blog/1001` 会返回“店铺/笔记不存在”。
- 登录 token 已同步改写，用户不需要重新登录；如果 token 里的用户 id 不在映射中，会被跳过。
- `tb_voucher_order` 后续通过雪花算法生成的新订单 id 仍然是长整型大数，不会和 1~160 的演示订单冲突。
- `benchmark_run.id`/`benchmark_sql.id` 也重排了，但 `run_id` 字符串没变，压测报告仍可按 `run_id` 关联。
- `tools/rebuild-business-data.sql` 已改为显式 `ROW_NUMBER()` 从 1 开始，
  重跑业务数据时不会再把 id 带回 1001/900... 的大号段。
