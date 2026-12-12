# 数据库迁移（Flyway）

本目录下的 `V*.sql` 由 Flyway 在应用启动时自动执行，**不要手工在数据库上执行**。

## 命名规则

```
V<版本号>__<描述>.sql      例：V2__add_user_balance.sql

V        固定前缀（大写）
版本号    数字，可带点：1、2、3、2.1
__       两个下划线（不是空格）
描述      下划线分隔的英文短句
```

执行顺序按版本号升序，**已执行过的脚本永远不要修改**——Flyway 会校验 checksum，改动会导致启动失败（`Validate failed`）。

## 三种环境的行为

| 环境 | 行为 |
|---|---|
| **全新库**（空 schema） | 依次执行 V1、V2…… |
| **已有库**（schema 非空、无 history 表） | 打基线：记为 V1（`type=BASELINE`），不重建表 |
| **已纳管库**（有 history 表） | 只执行比当前版本新的脚本 |

对应的配置（`application.yaml`）：

```yaml
spring:
  flyway:
    enabled: true
    locations: classpath:db/migration
    baseline-on-migrate: true     # 已有库直接打基线，不报错
    baseline-version: 1           # 基线版本 = V1
    validate-on-migrate: true     # 校验历史脚本未被篡改
```

## 当前版本

| 版本 | 内容 |
|---|---|
| `V1__baseline.sql` | 截至 2026-12 的全量表结构（16 张表 + 索引） |

`V1` 是从线上库 `mysqldump --no-data` 导出的快照，包含 `tb_user.balance`、`tb_pay_record`、`tb_async_task` 等后续演进的结果。

## 新增一次变更的步骤

```sql
-- 1) 新建文件：V2__add_shop_open_hours.sql
ALTER TABLE tb_shop ADD COLUMN open_hours VARCHAR(64) NULL COMMENT '营业时间';

-- 2) 重启应用（或执行 mvn flyway:migrate），Flyway 自动应用
-- 3) 检查：SELECT * FROM flyway_schema_history;
```

## 与 tools/sql 的关系

`tools/sql/*.sql` 是**开发期的临时脚本**（造数、重建、ID 重编号），不参与 Flyway：

| 脚本 | 性质 |
|---|---|
| `seed-business-data.sql` | 造数，可反复执行 |
| `rebuild-business-data.sql` | 数据重建，幂等 |
| `renumber-all-ids.sql` | 一次性数据迁移 |
| `harden-schema.sql`、`async-task.sql`、`payment.sql` | **已被 V1 基线吸收**，仅作历史参考 |

> 表结构变更统一走 `V*.sql`；`tools/sql` 只放数据类脚本。

## 常见问题

**Q：Flyway 提示 MySQL 8.4 未测试？**

```
Flyway upgrade recommended: MySQL 8.4 is newer than this version of Flyway
```

只是警告，功能正常。要消除可以升级 `flyway-core` 到支持 8.4 的版本。

**Q：改了 V1 之后启动报 checksum 不匹配？**

不要改已执行的脚本。把变更写成新的 `V2__xxx.sql`。若确定要重来（仅限开发环境），

```sql
DROP TABLE flyway_schema_history;
```

再启动会重新打基线。
