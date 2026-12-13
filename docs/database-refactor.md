# 业务表数据重构

> 最后核对：2026-12-13

## 1. 背景

`tb_shop` 通过高德 API 重建后，店铺 id 从旧数据的 1~80 变为 81~140，导致：

- `tb_blog.shop_id` 全部指向不存在的店铺；
- `tb_voucher.shop_id` 全部指向已删除的 24 号店；
- `tb_voucher_order` 有 100 条订单指向不存在的券 18；
- `tb_blog_comments`、`tb_user_info`、`tb_sign` 为空；
- `tb_follow` 存在重复关注。

本次把「演示用的业务数据」整体重建为与 60 家新店铺一致的数据集，
同时保留账号和压测历史。

## 2. 保留与重建范围

| 表 | 处理 | 当前行数 |
| --- | --- | --- |
| `tb_shop` | 保留（高德同步结果） | 60 |
| `tb_shop_type` | 保留 | 10 |
| `tb_user` | 保留账号，仅补空头像 | 1505 |
| `benchmark_run` | 保留（压测历史） | 7 |
| `benchmark_sql` | 保留（压测 SQL 统计） | 70 |
| `tb_blog` | 重建 | 60 |
| `tb_blog_comments` | 重建 | 192 |
| `tb_follow` | 重建 | 48 |
| `tb_user_info` | 重建 | 1505 |
| `tb_sign` | 重建 | 304 |
| `tb_voucher` | 重建 | 20 |
| `tb_seckill_voucher` | 重建 | 10 |
| `tb_voucher_order` | 重建 | 160 |

数据规则：

- 60 家店铺每家一篇探店笔记，作者在 1~20 号真实存在的用户中轮转；
- 每篇笔记 3 条一级评论，每 5 篇补 1 条回复，`tb_blog.comments` 与评论表严格一致；
- 1~20 号用户每人关注 3 个不同的用户，无自关注、无重复关注；
- 全部 1505 个账号各一条 `tb_user_info`，`fans/followee` 按 `tb_follow` 回填；
- 1~20 号用户本月 1 号到今天每天签到（当前为 2026-11-01 ~ 2026-11-19）；
- 10 个分类各挑一家店，配 1 张普通券 + 1 张秒杀券，共 20 张券；
- 每个秒杀券有 8 条订单，覆盖 6 种订单状态；库存 = 100 - 订单数；
- 笔记图片复用店铺本地图片；无图店铺使用 `/imgs/covers/*.svg` 分类封面；
- 空头像统一补 `/imgs/icons/default-icon.jpg`。

## 3. 执行方式

### 一键执行（推荐）

```powershell
pwsh -File tools\rebuild-business-data.ps1
```

脚本会：

1. 备份 8 张业务表到 `temp/business_before_refactor_<时间戳>.sql`；
2. 执行 `tools/sql/rebuild-business-data.sql`；
3. 清理并重建 Redis。

可选参数：

```powershell
# 跳过备份
pwsh -File tools\rebuild-business-data.ps1 -SkipBackup

# 只重建数据库，不动 Redis
pwsh -File tools\rebuild-business-data.ps1 -SkipRedis
```

### 只执行 SQL

```powershell
mysql -uroot -proot --default-character-set=utf8mb4 xiangli `
  -e "source tools/sql/rebuild-business-data.sql"
```

SQL 内部使用 `START TRANSACTION ... COMMIT`，中途失败会回滚，不会留下半套数据。

## 4. Redis 重建内容

| Key | 处理 |
| --- | --- |
| `blog:liked:{blogId}` | 清空后按 `tb_blog.liked` 重建 ZSet，成员是真实用户 id |
| `follows:{userId}` | 清空后按 `tb_follow` 重建 Set |
| `feed:{userId}` | 清空后按「关注的人发布的笔记」重建 ZSet |
| `sign:{userId}:yyyyMM` | 清空后按 `tb_sign` 重建 Bitmap |
| `seckill:stock:{voucherId}` | 清空后按 `tb_seckill_voucher.stock` 重建 |
| `seckill:order:{voucherId}` | 清空后按秒杀券订单重建下单用户 Set |

不会清理：`login:token:*`（登录态）、`cache:shop:*`（店铺缓存，同步店铺时已处理）。

## 5. 验证

### 数据库

```sql
-- 行数
SELECT 'tb_blog', COUNT(*) FROM tb_blog
UNION ALL SELECT 'tb_blog_comments', COUNT(*) FROM tb_blog_comments
UNION ALL SELECT 'tb_follow', COUNT(*) FROM tb_follow
UNION ALL SELECT 'tb_user_info', COUNT(*) FROM tb_user_info
UNION ALL SELECT 'tb_sign', COUNT(*) FROM tb_sign
UNION ALL SELECT 'tb_voucher', COUNT(*) FROM tb_voucher
UNION ALL SELECT 'tb_seckill_voucher', COUNT(*) FROM tb_seckill_voucher
UNION ALL SELECT 'tb_voucher_order', COUNT(*) FROM tb_voucher_order;

-- 悬空引用（都应为 0）
SELECT COUNT(*) FROM tb_blog b
LEFT JOIN tb_shop s ON s.id = b.shop_id
LEFT JOIN tb_user u ON u.id = b.user_id
WHERE s.id IS NULL OR u.id IS NULL;

SELECT COUNT(*) FROM tb_voucher v
LEFT JOIN tb_shop s ON s.id = v.shop_id
WHERE s.id IS NULL;

SELECT COUNT(*) FROM tb_voucher_order o
LEFT JOIN tb_voucher v ON v.id = o.voucher_id
WHERE v.id IS NULL;

-- 评论数一致性（应为 0）
SELECT COUNT(*) FROM tb_blog b
WHERE b.comments <> (SELECT COUNT(*) FROM tb_blog_comments c WHERE c.blog_id = b.id);
```

### 接口

```powershell
# 热门笔记：应返回 10 条，作者头像不为空
Invoke-RestMethod 'http://127.0.0.1:8081/blog/hot?current=1'

# 店铺优惠券：应返回普通券 + 秒杀券
Invoke-RestMethod 'http://127.0.0.1:8081/voucher/list/81'
```

### Redis

```powershell
redis-cli zcard blog:liked:1001      # 等于 tb_blog.liked
redis-cli scard follows:1            # 3
redis-cli zcard feed:1               # 关注的人发布的笔记数
redis-cli bitfield sign:1:202611 get u19 0
redis-cli get seckill:stock:2        # 92
redis-cli scard seckill:order:2      # 8
```

## 6. 回滚

备份文件是 `mysqldump --no-create-info --complete-insert` 格式，恢复前先确认表结构未变：

```powershell
mysql -uroot -proot --default-character-set=utf8mb4 xiangli `
  -e "source temp/business_before_refactor_<时间戳>.sql"
```

Redis 不需要回滚：脚本每次都会先清空再重建上述 key。

## 7. 注意事项

- 本次没有改表结构，只改数据；`tb_user` 的账号、手机号、密码字段未动，仅补空头像。
- 业务表 id 统一从 1 开始连续递增：`tb_blog` 1~60、`tb_blog_comments` 1~192、
  `tb_voucher` 1~20、`tb_voucher_order` 1~160。
  `tb_voucher_order` 后续由雪花算法生成的新订单 id 仍会远大于这些演示数据。
- 如果重跑本脚本，由于 `tb_user` 已连续为 1~1505，关注/签到/订单会按
  20 个演示用户重新生成（约 60/380/240 行），仍然保持 id 从 1 开始。
- 秒杀券库存已经按订单数扣减；如果后续手动改订单，需要同步改
  `tb_seckill_voucher.stock` 和 `seckill:stock:*`。
- `benchmark_*` 是历史压测记录，和业务数据没有外键关系，未做改动。
