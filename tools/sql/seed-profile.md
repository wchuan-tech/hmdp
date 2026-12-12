# 造数数据画像（seed profile）

> 配套脚本：`tools/sql/seed-business-data.sql`
> 目的：让「120 万行」这个数字可复现、可解释——知道每一行为什么长这样。

---

## 1. 量级参数

脚本顶部用会话变量控制，改完直接执行即可：

| 变量 | 默认值 | 含义 |
|---|---:|---|
| `@USER_COUNT` | 100,000 | 造的用户数 |
| `@BLOG_COUNT` | 100,000 | 造的笔记数（id 从 1 连续） |
| `@COMMENT_COUNT` | 300,000 | 评论数 |
| `@FOLLOW_COUNT` | 150,000 | 关注关系数 |
| `@SIGN_COUNT` | 200,000 | 签到记录数 |
| `@ORDER_COUNT` | 200,000 | 订单数 |
| `@REAL_USER_MAX` | 1,505 | 该 id 及以下视为真实用户，保留不动 |
| `@HOT_BLOGS` | `min(2000, @BLOG_COUNT)` | 评论集中在前 N 篇笔记上 |

默认参数合计 **约 120 万行**，灌数耗时约 30~60 秒（取决于磁盘）。

---

## 2. 各表造数规则

### tb_user（10 万）

| 字段 | 规则 |
|---|---|
| `id` | `@REAL_USER_MAX + 1` 起连续分配 |
| `phone` | `'137' + 8 位补零序号`（如 `13700000001`），满足唯一索引 |
| `nick_name` | `seeduserN` |
| `balance` | 10000 分（100 元），方便直接测支付 |

### tb_user_info（10 万）

| 字段 | 规则 |
|---|---|
| `city` | 桂林/南宁/柳州/阳朔/北海 轮转 |
| `fans` / `followee` | 先置 0，最后按 `tb_follow` 实际关系统一回填 |
| `birthday` | 不造（NULL），避免无意义的日期分布 |

### tb_blog（10 万）

| 字段 | 规则 |
|---|---|
| `shop_id` | 按 `tb_shop` 的实际 id 轮转（不是 1..N，因为店铺 id 有空洞） |
| `user_id` | 造数用户轮转 |
| `title` / `content` | 模板拼接店铺名，前缀 6 选 1、结尾 4 选 1 |
| `liked` | `(n * 37) % 500`，制造 0~499 的分档，让热榜有区分度 |
| `create_time` | `NOW() - (n % 400) 天`，**铺满 400 天** |

### tb_blog_comments（30 万）

| 字段 | 规则 |
|---|---|
| `blog_id` | `1 + (n % @HOT_BLOGS)` —— **只落在前 2000 篇笔记上** |
| `shop_id` | 从对应笔记带出 |
| `user_id` | 造数用户轮转 |
| `status` | 0（正常） |
| `create_time` | `NOW() - (n % 400) 天` |

**为什么这样造**：真实评论是幂律分布——少数爆款笔记占掉大部分评论。
均匀分配到 10 万篇笔记反而测不出热点行锁（实测同一篇笔记写评论只有 ~40 TPS）。

### tb_follow（15 万）

| 字段 | 规则 |
|---|---|
| `user_id` | 造数用户 |
| `follow_user_id` | 环形偏移（+1~+4），保证 `(user_id, follow_user_id)` 不重复 |

### tb_sign（20 万）

| 字段 | 规则 |
|---|---|
| `date` | **只造当月**（1~28 号） |

**为什么**：连续签到统计只读当月，历史月份的签到没有业务价值，只会白占空间。

### tb_voucher_order（20 万）

| 字段 | 规则 |
|---|---|
| `id` | `900000000000000000 + n`（与真实订单号段区分） |
| `voucher_id` | 关联已有的秒杀券（`tb_voucher` 实际 id） |
| `user_id` | `(n DIV 券数量) % 用户数`，与 `voucher_id` 组合后满足唯一约束 |
| `status` | 2（已支付） |
| `pay_time` | **与 `create_time` 相同** |

> 早期造数把 `status` 设成 2 但 `pay_time` 留 NULL，导致“已支付却没有支付时间”，
> 拿它做对账会直接对不上。脚本里已修正。

---

## 3. 造数的四个失真（必须知道）

| 失真 | 表现 | 影响 |
|---|---|---|
| **时间均匀** | 400 天按 `n % 400` 平均铺开 | 真实的冷热比不会这么均匀（我们测出 79.7% > 90 天） |
| **关系均匀** | 关注关系是环形偏移，不是社交网络的小世界结构 | 共同关注、粉丝分布的统计不真实 |
| **评论幂律但集中** | 2000 篇笔记吃掉 30 万评论（约 150 条/篇） | 热点行锁被放大，比真实业务更极端 |
| **无业务流水** | 没有退款、核销、支付流水的历史 | 状态机后半段的数据量为 0 |

**这些失真对“测性能”影响不大，但对“测业务正确性”有影响。**
如果要做业务回归，应该用小规模、贴近真实分布的数据（`@USER_COUNT=500` 等）。

---

## 4. 使用步骤

```powershell
# 0) 备份（重要）
& 'C:\Program Files\MySQL\MySQL Server 8.4\bin\mysqldump.exe' -uroot -proot xiangli `
    tb_blog tb_blog_comments tb_follow tb_sign tb_user_info tb_voucher_order `
    > backup-before-seed.sql

# 1) 造数（PowerShell 用 stdin，退出码才可靠）
Get-Content tools\sql\seed-business-data.sql -Raw |
  & 'C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe' -uroot -proot --default-character-set=utf8mb4 xiangli

# 2) 重置 Redis（登录态、秒杀库存、已购集合都失效了）
pwsh -File jmeter\reset.ps1 -Mode after

# 3) 验证
```

---

## 5. 校验 SQL

造完跑一遍，确认没有脏数据：

```sql
-- 关联完整性
SELECT COUNT(*) FROM tb_blog_comments c LEFT JOIN tb_blog b ON b.id=c.blog_id WHERE b.id IS NULL;
SELECT COUNT(*) FROM tb_voucher_order o LEFT JOIN tb_user u ON u.id=o.user_id WHERE u.id IS NULL;

-- 状态一致性
SELECT COUNT(*) FROM tb_voucher_order WHERE status=2 AND pay_time IS NULL;

-- 计数一致性
SELECT COUNT(*) FROM tb_blog b
 WHERE b.comments <> (SELECT COUNT(*) FROM tb_blog_comments c WHERE c.blog_id=b.id AND c.status=0);

-- 没有自己关注自己
SELECT COUNT(*) FROM tb_follow WHERE user_id = follow_user_id;
```

四条的期望结果都是 **0**。

---

## 6. 收尾

```sql
-- 数字表只用于造数，造完可以删（默认 100 万行约 70 MB）
DROP TABLE seed_seq;
```

脚本下次执行会自动重建。

---

## 7. 与真实数据的差异总结

| 维度 | 真实业务 | 本脚本 |
|---|---|---|
| 数据量 | 上线初期很小 | 直接到 120 万 |
| 分布 | 幂律、有明显热点 | 近似幂律（评论集中） |
| 时间 | 连续增长 | 均匀铺 400 天 |
| 关系 | 社交网络结构 | 环形偏移 |
| 业务闭环 | 支付/核销/退款齐全 | 只有“已支付”态 |

**结论：这套数据适合压测和索引验证，不适合业务正确性回归。**
