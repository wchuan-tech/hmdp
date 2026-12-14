# 秒杀模块测试笔记（功能测试 + 压力测试）

> 最后核对：2026-12-13

> 配套文档：
> - [秒杀压测与优化对比](./seckill-benchmark.md) —— 结果数据
> - [压测笔记](./load-testing-notes.md) —— 方法论与踩坑
>
> 本文档回答一个问题：**这个项目到底该测什么、怎么测、结果怎么判。**

---

## 一、测试定位：什么能测准，什么测不准

压测机与应用同机（笔记本），所以：

| 能测准 ✅ | 测不准 ❌ |
|---|---|
| 超卖 / 重复 / 漏单 | 绝对 QPS 上限 |
| 优化前后的**相对**差异 | 10 万并发 |
| 数据库压力削减 | 8 小时长稳 |
| 故障恢复 | 多机分布式 |
| 容量拐点的**趋势** | 生产级容量规划 |

**核心判断**：绝对值不可信，**相对值和业务数据完全可信**。

---

## 二、环境与前置检查

### 必需组件

| 组件 | 端口 | 启动方式 |
|---|---|---|
| Spring Boot 应用 | 8081 | IDEA: Run `XiangliApplication` |
| MySQL | 3306 | Windows 服务（开机自启） |
| Redis | 6379 | `C:\develop\Redis\redis-server.exe` |
| nginx（看板） | 8080 | `nginx-1.18.0\nginx.exe` |

### 开跑前 30 秒自检

```powershell
# 1. 四个端口都要 OK
foreach ($p in 8081,6379,8080,3306) {
  "{0} : {1}" -f $p, $(if (Test-NetConnection 127.0.0.1 -Port $p -InformationLevel Quiet -WarningAction SilentlyContinue) { 'OK' } else { 'DOWN' })
}

# 2. 应用日志出现「秒杀订单消费者已启动」

# 3. 没有残留的 JMeter 进程
Get-Process java | Select-Object Id, StartTime, CPU
```

**历史教训**：应用没启动完就压测 → 大量 `Connection refused` → 错误率虚高 80%。

---

## 三、判定标准（四个等式）

每次压测后核对以下条件。使用没有历史有效订单的测试券，压测期间不取消或退款。
计算占用库存的订单数时排除已取消（4）和已退款（6），重复购买检查也使用同一条件。

```
① 订单数 == min(并发数, 初始库存)
② DB 库存 >= 0  且  Redis 库存 >= 0
③ 初始库存 - Redis 库存 == DB 订单数
④ XPENDING stream.orders g1 第一行 == 0
```

```sql
SELECT stock FROM tb_seckill_voucher WHERE voucher_id = 14;
SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id = 14 AND status NOT IN (4, 6);
SELECT COUNT(*) FROM (
  SELECT user_id FROM tb_voucher_order WHERE voucher_id = 14 AND status NOT IN (4, 6)
  GROUP BY user_id HAVING COUNT(*) > 1
) t;
```

```bash
redis-cli GET seckill:stock:14
redis-cli XPENDING stream.orders g1
```

---

## 四、功能测试用例

### F1 · 基础正确性（500 并发 / 100 库存）

| 项 | 内容 |
|---|---|
| **目的** | 验证 500 并发下不超卖、不重复、不漏单 |
| **步骤** | `run-benchmark.ps1 -Threads 500 -Stock 100` |
| **预期** | 订单 100、DB 库存 0、Redis 库存 0、重复用户 0、PEL 0 |
| **状态** | ✅ **已实测通过** |

实测结果：

```
summary = 500 in 3~4s  Err: 0
db_stock=0  orders=100  duplicates=0  redis_stock=0  pending=0
RESULT: PASS
```

对照组（未优化版，直接读写 DB）：

```
db_stock = -1    ← 超卖
orders   = 101   ← 多卖 1 单
```

**这组 A/B 对比是整个项目最有说服力的数据。**

---

### F2 · 边界：库存 = 1，500 并发（不够分）

| 项 | 内容 |
|---|---|
| **目的** | **最容易暴露超卖的用例** —— 只要并发控制有漏洞，就会出现 ≥2 单 |
| **步骤** | `run-benchmark.ps1 -Threads 500 -Stock 1` |
| **预期** | 订单 **1**、DB 库存 0、其余 499 个返回“库存不足”、PEL 0 |
| **状态** | ⏳ 待测（应用未启动） |

**为什么这条最重要**：
库存 100 时，即使有轻微漏洞也可能被“库存充足”掩盖；库存 1 时，任何一次竞争都会被放大成 2 单、3 单。

---

### F3 · 边界：库存 = 并发数，100 并发 / 100 库存（人人有份）

| 项 | 内容 |
|---|---|
| **目的** | 验证“刚好够分”时不误杀 |
| **步骤** | `run-benchmark.ps1 -Threads 100 -Stock 100` |
| **预期** | 订单 100、库存 0、**库存不足 0 次** |
| **状态** | ⏳ 待测 |

**考察点**：`stock > 0` 的判断在最后一个库存被扣掉时是否正确（差一错误 off-by-one）。

---

### F4 · 边界：并发 < 库存，50 并发 / 100 库存（有余量）

| 项 | 内容 |
|---|---|
| **目的** | 验证没有并发冲突时不会误扣 |
| **步骤** | `run-benchmark.ps1 -Threads 50 -Stock 100` |
| **预期** | 订单 50、库存剩 50 |
| **状态** | ✅ **已实测通过** |

实测：

```
summary = 50  Err: 0
db_stock=50  orders=50  duplicates=0  redis_stock=50  pending=0
```

---

### F5 · 幂等：消息重复投递

| 项 | 内容 |
|---|---|
| **目的** | 验证唯一索引 + `DuplicateKeyException` 后照常 ACK |
| **步骤** | 压测完成后，手工把同一条消息重新 `XADD` 进 stream |
| **预期** | 订单数**不变**、PEL = 0、不出现重复订单 |
| **状态** | ⏳ 待测 |

```bash
# 手工重投一条（userId/voucherId 与已有订单相同）
redis-cli XADD stream.orders '*' userId 1001 voucherId 14 id 9999
```

**考察点**：如果捕获异常后忘了 ACK，消息会卡在 PEL 里反复重试 —— 这正是本项目踩过的坑。

---

### F6 · 幂等：同一用户重复请求

| 项 | 内容 |
|---|---|
| **目的** | 验证 Lua 里的 `SISMEMBER` 一人一单判断 |
| **步骤** | 用同一个 token 连发 10 次 |
| **预期** | 只有第 1 次成功，其余返回“不能重复下单”（HTTP 200） |
| **状态** | ⏳ 待测 |

---

### F7 · 故障：Redis 重启

| 项 | 内容 |
|---|---|
| **目的** | 验证 Pending 认领（XPENDING + XCLAIM）+ 重连后的自愈能力 |
| **步骤** | 压测中停掉 Redis → 重启 → 等待一个认领周期（默认空闲 30s + 扫描 10s） |
| **预期** | 恢复后 PEL 被消费到 0，最终订单数与库存对得上 |
| **状态** | ⏳ 待测 |

**考察点**：`stream.orders` 里的消息在 Redis 重启后是否还在（取决于 `appendonly` 配置）。

---

### F8 · 故障：消费异常

| 项 | 内容 |
|---|---|
| **目的** | 验证「消费失败不 ACK → 留在 PEL → 被认领重试 → 超过上限转死信」 |
| **步骤** | 注入一条 `userId` 非数字的消息（必然处理失败），观察 `XPENDING` 与死信队列 |
| **预期** | 前几次留在 PEL 被反复认领；投递次数达到 `max-delivery`（默认 5）后转入 `stream.orders.dlq`，PEL 归零 |
| **状态** | ⏳ 待测 |

---

## 五、压力测试用例

### P1 · 阶梯加压，找拐点

| 并发 | 目的 | 已测数据 |
|---|---|---|
| 50 | 无排队，测**单请求处理能力** | Avg 16~160 ms（环境差异大） |
| 100 | 轻负载 | —— |
| 200 | 接近拐点 | Avg 567 ms |
| 500 | 过载区 | Avg 700~1000 ms |

**产出**：一张「并发 - RT」曲线，**看形状不看绝对值**。

---

### P2 · 连接池对照（单一变量）

| 配置 | Avg RT | 理论 QPS |
|---|---|---|
| `max-active: 10` | **168 ms** | ≈ 2,976 /s |
| `max-active: 100` | **71 ms** | ≈ 7,042 /s |

**只改一个参数，RT 差 2.4 倍** —— 这就是“排除法定位瓶颈”。
详见 [load-testing-notes.md 第十一节](./load-testing-notes.md)。

---

### P3 · 版本对照（优化前 vs 优化后）

| 指标 | 未优化 | 优化后 |
|---|---|---|
| DB 库存 | **-1** | **0** |
| 订单数 | **101** | **100** |
| 重复用户 | 0 | 0 |
| Redis | 未使用 | 库存 0 / 100 买家 / PEL 0 |

---

### P4 · 削峰验证（数据库压力计数）

500 个请求前后，读取 MySQL 全局计数器：

| 指标 | 增量 | 说明 |
|---|---|---|
| `Com_update` | **+101** | 100 次扣库存（消费端）+ 1 次 reset |
| `Com_insert` | **+100** | 正好 100 个订单 |
| `Com_select` | +317 | 消费端 COUNT 幂等检查等 |
| `Innodb_row_lock_waits` | +83 | 消费端抢同一行 |

**结论：请求线程 0 条 SQL，数据库只处理了成功的 100 单。**

对比未优化版：500 请求 × (1 SELECT + 1 UPDATE) = **1000 条 SQL**。

---

## 六、测试矩阵总表（一页速查）

| # | 类型 | 用例 | 参数 | 判定 | 状态 |
|---|---|---|---|---|---|
| F1 | 功能 | 基础正确性 | 500 并发 / 100 库存 | 订单 100、库存 0、PEL 0 | ✅ |
| F2 | 功能 | **边界：不够分** | 500 并发 / **1 库存** | **订单 1** | ⏳ |
| F3 | 功能 | 边界：人人有份 | 100 并发 / 100 库存 | 订单 100、0 库存不足 | ⏳ |
| F4 | 功能 | 边界：有余量 | 50 并发 / 100 库存 | 订单 50、库存剩 50 | ✅ |
| F5 | 功能 | 幂等：消息重投 | 手工 XADD | 订单数不变、PEL 0 | ⏳ |
| F6 | 功能 | 幂等：重复请求 | 同 token × 10 | 只有 1 单成功 | ⏳ |
| F7 | 故障 | Redis 重启 | 停/启 Redis | 恢复后 PEL 0、对账一致 | ⏳ |
| F8 | 故障 | 消费异常 | 人为抛异常 | 滞留 PEL → 修复后归零 | ⏳ |
| P1 | 压力 | 阶梯找拐点 | 50/100/200/500 | 画 RT 曲线 | ✅ |
| P2 | 压力 | 连接池对照 | 10 vs 100 | 168 → 71 ms | ✅ |
| P3 | 压力 | 版本对照 | demo/before vs 优化 | -1 vs 0 | ✅ |
| P4 | 压力 | 削峰验证 | 计数器增量 | SQL 1000 → 200 | ✅ |

---

## 七、实测数据汇总（2026-11-18 会话）

### 业务数据

| 场景 | 订单 | DB 库存 | Redis 库存 | 重复 | PEL | 结果 |
|---|---|---|---|---|---|---|
| 500 并发 / 100 库存（优化后） | 100 | 0 | 0 | 0 | 0 | ✅ PASS |
| 500 并发 / 100 库存（未优化） | **101** | **-1** | —— | 0 | —— | ❌ 超卖 |
| 50 并发 / 100 库存 | 50 | 50 | 50 | 0 | 0 | ✅ PASS |

### 性能数据

| 场景 | Avg | P99 | Min | 说明 |
|---|---|---|---|---|
| 50 并发（轻载） | 16 ms | —— | —— | 接近单请求处理耗时 |
| 500 并发（池 100） | 71 ms | —— | —— | 开始排队 |
| 500 并发（池 10） | 168 ms | —— | —— | **连接池瓶颈** |
| 500 并发（关 jtl 刷盘） | 944 ms | 1666 ms | **2 ms** | Min 证明应用处理只要 2ms |

### JVM 数据（500 并发压测）

```
线程总数  : 508（其中 http-nio 419）
BLOCKED   : 0
死锁      : 无
YGC       : +1 次（+11 ms）
Full GC   : 0
堆        : 110 MB → 120 MB（+10 MB）
```

**结论：JVM 层完全健康，瓶颈不在 GC / 锁。**

---

## 八、常见失败模式与解读

| 现象 | 根因 | 怎么查 |
|---|---|---|
| 错误率 80%，`Connection refused` | 应用没启动完 / accept 队列溢出 | 看 `Connect Time` 是否为 0~几 ms |
| 错误率虚高但业务正确 | 断言把“库存不足”判成失败 | 断言应判 **HTTP 200** |
| 样本数翻倍 | 监听器 Filename + `-l` 双写 | 检查 jmx 的 `filename` |
| 样本数少于线程数 | CSV token 用完 + `stopThread=true` | 看 CSV 行数 |
| Avg 突然 1~3 秒 | 连接排队 / 压测机被占满 | `Connect` vs `Latency` 拆解 |
| Full GC 频繁 | 内存泄漏或堆太小 | `jstat -gcutil` + `jmap -histo` |
| BLOCKED 线程多 | 锁竞争 | `jstack` 看 `waiting to lock` |
| 订单数 < 成功数 | 消息丢失 / 消费失败 | `XPENDING` 看 PEL |

---

## 九、工具命令速查

```powershell
# 一键压测（任意目录可用）
pwsh -File .\jmeter\run-benchmark.ps1 -Threads 500 -Stock 100

# 只重置数据
pwsh -File .\jmeter\reset.ps1 -Mode after -Stock 100

# JVM 体检（双击也行）
jmeter\check-jvm.bat

# 从 jtl 重新生成看板数据
pwsh -File .\jmeter\gen-dashboard.ps1
```

```powershell
# JVM 三件套
& "$env:JAVA_HOME\bin\jps.exe" -l
& "$env:JAVA_HOME\bin\jstat.exe" -gcutil <pid> 1000 5
& "$env:JAVA_HOME\bin\jstack.exe" <pid> > threads.txt
& "$env:JAVA_HOME\bin\jcmd.exe" <pid> GC.heap_info
```

**看板**：<http://localhost:8080/dashboard/> ｜ **JMeter 报告**：<http://localhost:8080/jmeter/>

---

## 十、面试话术

> “这个项目我主要测两类东西：**功能上的一致性**，和**压力下的相对差异**。
>
> 功能上用 A/B 对照：未优化版 500 并发把 100 库存扣成 -1、卖出 101 单；优化后精确归零、100 单、PEL 0。
> 另外专门测了边界——**库存 1 个时的并发**，这是最容易暴露超卖的场景，因为库存 100 时轻微漏洞会被掩盖。
>
> 压力上我不追求绝对 QPS，因为压测机和应用同机，绝对值不可信。我做的是**单一变量对照**：
> 把 Redis 连接池从 100 调到 10，RT 从 71ms 涨到 168ms、吞吐掉 58%，由此定位瓶颈。
>
> 判定标准不是‘跑通没报错’，而是四个等式：订单数 = min(并发,库存)、库存不为负、初始库存 - Redis 库存 = 订单数、PEL = 0。”

---

## 十一、下一步待办

- [ ] F2 库存 = 1 的边界测试（**优先级最高**）
- [ ] F3 库存 = 并发 的 off-by-one 测试
- [ ] F5 / F6 幂等测试
- [ ] F7 / F8 故障注入测试
- [ ] 去掉 `-XX:TieredStopAtLevel=1` 后重跑 P2，看 RT 变化
