# 表结构加固

> 最后核对：2026-12-13

## 1. 背景

重编号后对表结构做了一轮规范检查，修复了会导致实际问题的类型问题，
并补上唯一约束和高频查询索引。

## 2. 代码修改

### 2.1 `UserInfo` 主键策略

`tb_user_info.user_id` 是与 `tb_user.id` 共享的主键，不是自增列。
实体原来标了 `IdType.AUTO`，以后插入 `UserInfo` 时可能走错策略。

```java
// 修改前
@TableId(value = "user_id", type = IdType.AUTO)

// 修改后
@TableId(value = "user_id", type = IdType.INPUT)
```

### 2.2 `UserInfo.level` 类型

数据库是 `tinyint unsigned`（0~9 级），实体原来是 `Boolean`，
2~9 级都会被序列化成 `true`，等级信息丢失。

```java
// 修改前
private Boolean level;

// 修改后
private Integer level;
```

### 2.3 关注接口幂等

`tb_follow` 新增 `(user_id, follow_user_id)` 唯一约束后，重复点击关注
不能再直接 `save`，否则会抛 `DuplicateKeyException`。
[FollowServiceImpl.java](../xiangli/src/main/java/com/xiangli/modules/social/service/impl/FollowServiceImpl.java)
已改为先查是否存在，不存在才插入；无论是否存在都补一次 Redis 关注集合。
并发下两个请求同时通过 count 检查时，后一个插入会命中唯一约束，
代码捕获 `DuplicateKeyException` 并按幂等成功处理。

## 3. 数据库修改

迁移脚本：[tools/sql/harden-schema.sql](../tools/sql/harden-schema.sql)

| 修改 | 目的 |
| --- | --- |
| `tb_blog.shop_id` 改为 `BIGINT UNSIGNED` | 与 `tb_shop.id` 类型对齐 |
| `tb_blog` 增加 `idx_blog_user`、`idx_blog_shop` | 我的笔记、店铺笔记查询 |
| `tb_blog_comments` 增加 `idx_comment_blog`、`idx_comment_parent` | 评论列表、回复查询 |
| `tb_follow` 增加 `uk_user_follow(user_id, follow_user_id)` | 防止重复关注 |
| `tb_follow` 增加 `idx_follow_user(follow_user_id)` | 粉丝/Feed 查询 |
| `tb_sign` 增加 `uk_user_date(user_id, date)` | 防止同一天重复签到 |
| `tb_voucher` 增加 `idx_voucher_shop(shop_id)` | 店铺优惠券列表 |
| `tb_voucher_order` 增加 `idx_order_voucher(voucher_id)` | 按券统计订单 |

## 4. 执行与回滚

执行前已全库备份到：

```text
temp/before_schema_hardening_20261119.sql
```

执行迁移：

```powershell
mysql -uroot -proot --default-character-set=utf8mb4 xiangli `
  -e "source tools/sql/harden-schema.sql"
```

注意：该脚本是一次性迁移，重复执行会报 `Duplicate key name`。
如果要从空库重新初始化，直接在新库上执行一次即可。

回滚：

```powershell
mysql -uroot -proot --default-character-set=utf8mb4 xiangli `
  -e "source temp/before_schema_hardening_20261119.sql"
```

## 5. 验证

```sql
-- shop_id 类型
SELECT column_name, column_type
FROM information_schema.columns
WHERE table_schema='xiangli' AND table_name='tb_blog' AND column_name='shop_id';
-- bigint unsigned

-- 唯一约束与索引
SELECT table_name, index_name, non_unique, GROUP_CONCAT(column_name ORDER BY seq_in_index) cols
FROM information_schema.statistics
WHERE table_schema='xiangli'
  AND table_name IN ('tb_blog','tb_blog_comments','tb_follow','tb_sign','tb_voucher','tb_voucher_order')
GROUP BY table_name, index_name, non_unique
ORDER BY table_name, index_name;
```

接口回归：

```powershell
Invoke-RestMethod 'http://127.0.0.1:8081/blog/hot?current=1'
Invoke-RestMethod 'http://127.0.0.1:8081/shop/1'
Invoke-RestMethod 'http://127.0.0.1:8081/voucher/list/1'
```

`UserInfo` 实体改动需要重启应用后生效；重启后 `/user/info/1` 的 `level`
会返回 0~9 的数字，而不是 `true/false`。

## 6. 未改动的部分

- `tb_follow.id`、`tb_voucher_order.id`、`benchmark_*` 仍是 signed bigint。
  这些字段不参与外键类型匹配，暂不强行改 unsigned。
- `tb_voucher_order` 的订单号策略仍保持“演示数据 1~160 + 新订单雪花号”。
  如果要求订单号全部是雪花号，需要把 `tb_voucher_order` 排除在“从 1 重编号”之外，
  这是另一个业务取舍，见 [docs/id-renumber.md](id-renumber.md)。
