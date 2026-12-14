# 订单模块设计：状态机、可靠异步与余额支付

> 最后核对：2026-12-13

> 适用代码：`modules/order/**`、`infrastructure/task/**`、`tools/sql/{async-task,payment}.sql`
>
> 本文既是设计说明，也是踩坑记录。所有数字都来自本项目的实测，不是估算。

---

## 0. 摘要

| 维度 | 结论 |
|---|---|
| 订单状态 | 6 态状态机，全部迁移用「带前置状态的条件更新」实现，不需要分布式锁 |
| 秒杀链路 | Redis Lua 预占库存 → Stream 异步落库 → 超时任务释放 |
| 支付 | 余额支付，扣款用 `WHERE balance >= amount` 条件更新 + 流水唯一索引 |
| 可靠异步 | 本地消息表（同库同事务入队 + 抢占执行 + 指数退避 + 僵尸回收），不引入 MQ |
| 消息消费 | Redis Stream + 主动认领空闲 Pending + 投递超限转死信 |

---

## 1. 背景与设计目标

### 1.1 改造前的问题

改造前，秒杀链路到「订单落库」就断了：

| 能力 | 改造前 |
|---|---|
| 下单 | ✅ Redis Lua 预扣 + Stream 异步落库 |
| 查询我的订单 | ❌ 没有接口 |
| 支付 | ❌ 状态永远停在 1（未支付） |
| 取消 | ❌ 没有 |
| 超时未支付 | ❌ 订单永远挂着，库存永远扣着 |
| 退款 / 核销 | ❌ 状态码 3~6 定义了但没人用 |

异步能力也只有两套，都不具备「延迟执行 + 失败重试」：

- **Redis Stream**：削峰、ACK 都可以，但没有延迟消息，失败只能靠 PEL 兜底重投
- **线程池**：粉丝推送用它，进程重启任务就丢

### 1.2 设计目标（不变量）

| # | 不变量 | 保障手段 |
|---|---|---|
| I1 | 一笔订单只扣一次钱 | 余额条件更新 + 订单状态条件更新 + 流水唯一索引 |
| I2 | 一笔订单只退一次钱 | `(order_id, direction)` 唯一索引 |
| I3 | 超时未支付必定释放库存 | 延迟任务 + 取消幂等 |
| I4 | 已核销的券不能退 | 退款迁移的前置状态是 `status=2` |
| I5 | 异步任务不丢 | 本地消息表，与业务同库同事务 |

---

## 2. 领域模型

### 2.1 状态机

`tb_voucher_order.status` 的语义：

| 值 | 状态 | 说明 |
|---:|---|---|
| 1 | 待支付 | 下单后的初始状态 |
| 2 | 已支付 | 支付成功 |
| 3 | 已核销 | 到店使用，终态 |
| 4 | 已取消 | 超时或主动取消，终态 |
| 5 | 退款中 | 已提交退款申请，等待处理 |
| 6 | 已退款 | 退款完成，终态 |

```
1 待支付 ──支付──> 2 已支付 ──核销──> 3 已核销
   │                   │
   │                   └──申请退款──> 5 退款中 ──延迟任务──> 6 已退款
   └──超时/主动取消──> 4 已取消
```

### 2.2 状态迁移矩阵

每一行都是「带前置状态的条件更新」，影响行数为 0 即表示当前状态不允许该操作：

```sql
-- 支付（同时扣款，见 4.2）
UPDATE tb_voucher_order SET status = 2, pay_time = NOW()
 WHERE id = ? AND status = 1;

-- 取消
UPDATE tb_voucher_order SET status = 4
 WHERE id = ? AND status = 1;

-- 核销
UPDATE tb_voucher_order SET status = 3, use_time = NOW()
 WHERE id = ? AND status = 2;

-- 申请退款（这条 WHERE 顺带让「已核销不能退款」自动成立）
UPDATE tb_voucher_order SET status = 5
 WHERE id = ? AND status = 2;

-- 完成退款
UPDATE tb_voucher_order SET status = 6, refund_time = NOW()
 WHERE id = ? AND status = 5;
```

### 2.3 金额单位约定

**所有金额字段一律用「分」（`bigint`）**，不出现浮点：

| 字段 | 单位 | 示例 |
|---|---|---|
| `tb_voucher.pay_value` | 分 | 8000 = 80 元 |
| `tb_voucher.actual_value` | 分 | 10000 = 100 元 |
| `tb_user.balance` | 分 | 10000 = 100 元 |
| `tb_pay_record.amount` | 分 | 8000 = 80 元 |

前后端交互也传分，**只在渲染时除以 100**（见 8.2 的踩坑）。

### 2.4 标识符约定

| 标识符 | 生成方式 | 传输格式 |
|---|---|---|
| 用户 / 店铺 / 笔记 / 券 | MySQL 自增 | JSON `number` |
| **订单号** | Redis 自增序列（18 位） | **JSON `string`** |

订单号超过 JS 的 `Number.MAX_SAFE_INTEGER`（2^53-1），必须以字符串传输，详见 8.1。

---

## 3. 接口契约

| 方法 | 路径 | 迁移 | 说明 |
|---|---|---|---|
| POST | `/voucher-order/seckill/{voucherId}` | — | 秒杀下单，返回订单号（字符串） |
| GET | `/voucher-order/my?status=&size=&lastId=` | — | 我的订单，游标分页 |
| GET | `/voucher-order/{id}` | — | 订单详情，校验归属 |
| POST | `/voucher-order/{id}/pay` | 1 → 2 | 余额支付 |
| POST | `/voucher-order/{id}/cancel` | 1 → 4 | 取消并回补库存 |
| POST | `/voucher-order/{id}/use` | 2 → 3 | 核销 |
| POST | `/voucher-order/{id}/refund` | 2 → 5 | 申请退款，退款由延迟任务完成 |
| GET | `/user/balance` | — | 当前用户余额（分） |

**返回结构**：`OrderVO`，券信息按 id 批量查，避免 N+1。

**分页**：`size`（默认 10，上限 50）+ `lastId` 游标，`ORDER BY id DESC`。

---

## 4. 核心链路

### 4.1 下单：Redis 预占 + Stream 异步落库

```
请求线程                         后台消费线程
  │                                  │
  ├─ seckill.lua（原子）              │
  │   ├ 判库存 / 判一人一单           │
  │   ├ DECR stock                    │
  │   ├ SADD ordered                  │
  │   └ XADD stream.orders ──────────>│ XREADGROUP
  └─ 直接返回订单号                    │   ├ 抢用户锁
                                       │   ├ 事务：幂等校验 + 扣库存 + 落单
                                       │   └ ACK
```

请求线程只碰 Redis，不碰数据库；落库失败时消息留在 PEL，由消费者自己认领重试（见 6.5）。

### 4.2 支付：四步同一事务

```java
// PaymentService.pay()
// 1. 扣余额：条件更新，余额不足时影响 0 行，从数据库层挡住负数
UPDATE tb_user SET balance = balance - #{amount}
 WHERE id = #{userId} AND balance >= #{amount};

// 2. 订单 1 → 2：条件更新，并发重复提交只有一个能成功
UPDATE tb_voucher_order SET status = 2, pay_time = NOW()
 WHERE id = #{orderId} AND status = 1;

// 3. 写支付流水
INSERT INTO tb_pay_record (order_id, user_id, amount, direction, channel)
VALUES (?, ?, ?, 1, 1);
```

三步在同一个 `@Transactional` 里：

- 第 1 步返回 0 行 → 直接返回「余额不足」，不进入后续
- 第 2 步返回 0 行 → 抛异常，把第 1 步的扣款一起回滚
- 第 3 步唯一索引冲突 → 事务回滚，不会重复记账

### 4.3 取消与超时释放

取消分两种入口，走同一段逻辑（`OrderCanceler`）：

```java
// 条件更新：只有未支付能取消，返回 0 行说明已被支付/取消
UPDATE tb_voucher_order SET status = 4 WHERE id = ? AND status = 1;

// 三处回补（见 5.2）
UPDATE tb_seckill_voucher SET stock = stock + 1 WHERE voucher_id = ?;
INCR seckill:stock:{voucherId}
SREM seckill:order:{voucherId} {userId}
```

超时入口是延迟任务 `CANCEL_ORDER`（默认 30 分钟），到期时若订单仍为待支付才取消。

### 4.4 退款：延迟任务 + 原路退回

```
用户点「申请退款」
   ↓  2 → 5，入队 REFUND_ORDER（延迟 10 秒，模拟渠道异步回调）
延迟任务到期
   ↓  5 → 6 + 写退款流水 + 余额入账 + 库存回补
```

退款流水先写、余额后加，靠 `(order_id, direction=2)` 唯一索引保证「只退一次」：

```java
try {
    payRecordMapper.insert(退款流水);
} catch (DuplicateKeyException e) {
    return;   // 已退过
}
UPDATE tb_user SET balance = balance + #{amount} WHERE id = #{userId};
```

### 4.5 核销

```sql
UPDATE tb_voucher_order SET status = 3, use_time = NOW()
 WHERE id = ? AND status = 2;
```

已核销是终态，不能再退款——这一点由 4.4 的前置状态 `status = 2` 保证，不需要额外的判断。

---

## 5. 一致性设计

### 5.1 幂等的三种手段

| 手段 | 用在哪 | 为什么够用 |
|---|---|---|
| 条件更新 | 所有状态迁移、余额扣减 | 一条 SQL 完成「判断 + 修改」，天然原子 |
| 唯一索引 | 订单主键防重投，同用户同券仅状态 4、6 释放购买资格，流水 `(order_id, direction)` | 兜住消息重投、并发重复提交 |
| 抢占更新 | 本地消息表 `status: 0 → 3` | 多实例/多线程下只有一个执行者 |

没有引入分布式锁：状态机 + 唯一索引已经覆盖了所有并发场景，加锁只会增加故障点。

### 5.2 库存回补的三处一致性

取消和退款都要把券退回库存，涉及三处，缺一处就会出现脏状态：

```java
// 1. DB 库存
UPDATE tb_seckill_voucher SET stock = stock + 1 WHERE voucher_id = ?;

// 2. Redis 库存（秒杀预扣减读的就是它）
INCR seckill:stock:{voucherId}

// 3. 已购集合（漏了这条，用户会看到「有库存但提示不能重复下单」）
SREM seckill:order:{voucherId} {userId}
```

第三处最容易漏。顺序上先 DB 后 Redis，由「谁把订单状态改掉」的那一次执行驱动，不会重复回补。

### 5.3 事务边界

| 操作 | 事务范围 |
|---|---|
| 落单 | 幂等校验 + 扣 DB 库存 + 插订单 + 入队超时任务 |
| 支付 | 扣余额 + 改状态 + 写流水 |
| 取消 | 改状态 + 回补 DB 库存（Redis 回补在事务外，允许重放） |
| 退款 | 改状态 + 写流水 + 余额入账 + 回补库存 |

Redis 操作不放进数据库事务——Redis 不支持回滚，放进去只会制造「数据库回滚了、Redis 已经改了」的不一致。

---

## 6. 可靠异步：本地消息表

### 6.1 选型：为什么不上 RocketMQ

| 维度 | 本地消息表 | RocketMQ |
|---|---|---|
| 部署 | 0 个新组件 | NameServer + Broker + 控制台 |
| 延迟消息 | `execute_at` 字段，精度 = 扫描间隔（2 秒） | 原生 18 个延迟级别 |
| 可靠性 | 与业务同库同事务 | 事务消息 |
| 重试 / 死信 | 自己实现（退避 + 失败终态） | 内置 |
| 吞吐 | 每秒几十条没问题 | 十万级 |
| 多消费组 / 跨服务 | 不支持 | 支持 |

本项目只有两个延迟任务、量级每秒几十条，用不上 Broker 的吞吐与多消费组。
**触发换 MQ 的条件**：跨服务调用、多消费组、任务量到每秒上千条。

### 6.2 表结构

```sql
CREATE TABLE tb_async_task (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  type        VARCHAR(32)  NOT NULL COMMENT '任务类型',
  biz_key     VARCHAR(64)  NOT NULL COMMENT '业务去重键',
  payload     VARCHAR(512) NOT NULL DEFAULT '',
  status      TINYINT      NOT NULL DEFAULT 0 COMMENT '0 待执行 1 成功 2 失败 3 执行中',
  execute_at  DATETIME     NOT NULL COMMENT '最早执行时间',
  retry_count INT          NOT NULL DEFAULT 0,
  last_error  VARCHAR(255) DEFAULT NULL,
  create_time TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  update_time TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_biz_key (biz_key),
  KEY idx_status_exec (status, execute_at)
);
```

- `uk_biz_key`：同一业务只能有一条任务，重复入队被静默忽略
- `idx_status_exec`：扫描走 `status=0 AND execute_at<=NOW()` 的范围

### 6.3 入队与业务同事务

```java
// VoucherOrderServiceImpl.createVoucherOrder()，本身是 @Transactional
save(voucherOrder);
asyncTaskService.enqueue(
        CancelOrderHandler.TYPE,
        "cancel:order:" + voucherOrder.getId(),
        voucherOrder.getId().toString(),
        Duration.ofMinutes(timeoutMinutes));
```

订单提交任务才提交，订单回滚任务也回滚——不存在「订单写成功、消息没发出去」的窗口。

### 6.4 调度与抢占

```java
@Scheduled(fixedDelayString = "${xiangli.async-task.scan-interval-ms:2000}")
public void scan() { asyncTaskService.runDueTasks(50); }
```

执行前先抢状态，抢到才跑：

```java
int claimed = baseMapper.update(null, new UpdateWrapper<AsyncTask>()
        .set("status", STATUS_RUNNING)
        .eq("id", task.getId())
        .eq("status", STATUS_WAITING));
if (claimed == 0) continue;   // 被别的线程/实例抢走
```

### 6.5 退避与僵尸回收

失败按 10s / 20s / 40s / 80s / 160s 退避（`Math.min(300, 10 << (retry-1))`），
超过 5 次置为失败终态并记录 `last_error`。

如果执行任务的进程中途被杀，任务会永远停在「执行中」，所以每轮扫描前先回收：

```sql
UPDATE tb_async_task SET status = 0
 WHERE status = 3 AND update_time < NOW() - INTERVAL 5 MINUTE;
```

### 6.6 处理器 SPI

```java
public interface AsyncTaskHandler {
    String type();
    void handle(String payload) throws Exception;
}
```

加新任务类型只需新增一个 `@Component`，无需改调度器。目前注册了两个：

| 类型 | 延迟 | 作用 |
|---|---|---|
| `CANCEL_ORDER` | 30 分钟 | 未支付则取消并回补库存 |
| `REFUND_ORDER` | 10 秒 | 退款中 → 已退款，回补库存 + 余额入账 |

---

## 7. 故障与边界

### 7.1 消费者自己认领 Pending

主循环只读 `>`（新消息），已投递未 ACK 的消息不在其中。原先靠独立巡检线程回捞，
现在改为**消费者在启动/恢复阶段与消费循环空隙里自己认领**：

```java
XPENDING stream.orders g1          // 取全组 Pending，含每条的投递次数
  └─ 挑出空闲 > claimMinIdle(30s) 的
       └─ XCLAIM 转移到自己名下 → 重新消费
```

好处：没有额外线程、任一存活消费者都能接管宕机实例遗留的消息。

### 7.2 毒消息与死信

同一条消息反复失败会无限重试。用 `XPENDING` 返回的投递次数做闸门：

```java
if (deliveryCount >= maxDelivery) deadLetter(message);
```

死信写入顺序：**先写 `stream.orders.dlq`，再 ACK + 删除原消息**；写死信失败则保留在 PEL 等下一轮。
多个消费者会同时发现同一条毒消息，用 `SETNX lock:dlq:{recordId}` 选一个执行者，避免死信队列出现副本。

### 7.3 延迟消息的替代

Stream 没有延迟消息能力。需求侧的两个延迟场景（超时取消、退款处理）统一由本地消息表的
`execute_at` 承接，精度 = 扫描间隔（2 秒），对本业务足够。

---

## 8. 工程实践：踩坑记录

### 8.1 分布式 ID 的序列化精度丢失

**现象**：点击「去支付」提示「订单不存在」，但订单明明在列表里。

**根因**：订单号由 Redis 自增序列生成，18 位（如 `668935182052491267`）。
JSON 默认把 `Long` 序列化成 `number`，前端 `JSON.parse` 后用 IEEE 754 双精度浮点表示：

```
JS 安全整数上限   9007199254740991（16 位）
实际订单号        668935182052491267（18 位）
JSON.parse 之后   668935182052491300   ← 末三位被抹平
```

前端再把这个被抹平的数字传给后端，自然查不到订单。

**修复**：

| 层 | 做法 |
|---|---|
| DTO | `OrderVO.id` 由 `Long` 改为 `String` |
| 接口 | 秒杀返回 `Result.ok(String.valueOf(orderId))` |
| 前端 | 禁止对订单号做 `Number()` 转换，`data-*` 属性原样回传 |

**工程规范**：

- 后端所有**非自增主键**（雪花 ID、Redis 序列）在 DTO 里一律用 `String` 暴露，
  或在字段上加 `@JsonSerialize(using = ToStringSerializer.class)`
- 前端拿到 id 只做字符串拼接，不参与数值运算
- 这类问题在自测时很难发现——**只有 id 超过 2^53 才会暴露**，而它取决于发号器初始值

### 8.2 金额单位不统一（分 vs 元）

**现象**：余额 100 元显示成 `¥10000`。

**根因**：后端金额统一用「分」，前端复用了给店铺均价写的 `yuan()`（那一列存的就是元）。
同一份 UI 代码里混用了两种单位的格式化函数。

**修复**：新增 `fen2yuan()`，订单页的余额、抵扣、实付统一调用：

```js
function fen2yuan(value) { return (Number(value) / 100).toFixed(2); }
```

**工程规范**：

- 金额字段**命名带单位**（`payValueFen` 或注释标 `分`），接口文档写明单位
- 后端不返回浮点金额，避免 `0.1 + 0.2` 类问题
- 前端只保留一个「分转元」入口，禁止各处自行除 100

### 8.3 `@MapperScan` 误扫非 Mapper 接口

**现象**：启动报 `expected single matching bean but found 2: asyncTaskServiceImpl, IAsyncTaskService`。

**根因**：`@MapperScan("com.xiangli.infrastructure.task")` 会把包下**所有接口**注册成 Mapper，
`IAsyncTaskService`、`AsyncTaskHandler` 也被当成了 Mapper，于是同一类型出现两个 Bean。

**修复**：把 `AsyncTaskMapper` 拆到 `infrastructure/task/mapper` 子包，只扫这个包。

**规范**：Mapper 接口必须独立成包，不要和 service 接口混放。

### 8.4 循环依赖的拆解

`OrderCanceler` / `OrderRefunder` 只依赖 Mapper 和 `ISeckillVoucherService`，不依赖
`IVoucherOrderService`——否则会形成：

```
VoucherOrderService → IAsyncTaskService → List<AsyncTaskHandler>
                    → CancelOrderHandler → VoucherOrderService   ← 环
```

把「取消/退款」这段无状态逻辑抽成独立 Component，环就断了。

### 8.5 Stream 没有延迟消息

最初想用 `XADD` + 时间戳实现延迟，但 Stream 的读取语义是「按 id 顺序」，做不到「到期才可见」。
最终拆成两个通道：**即时落库走 Stream，延迟任务走本地消息表**。

---

## 9. 验证记录

### 9.1 功能用例

| 用例 | 结果 |
|---|---|
| 余额 0 抢券 | ✅ 抢到订单（待支付），库存已预占 |
| 余额 0 支付 | ✅ 拒绝「余额不足，还需 80.00 元」，订单仍待支付，无流水 |
| 充值 100 元后支付 | ✅ 成功，余额 10000 → 2000 分，写入 1 条支付流水 |
| 重复支付 | ✅ 拒绝，余额不再扣 |
| 申请退款 + 14 秒 | ✅ 订单已退款，余额回到 10000 分，写入退款流水，库存回补 |
| 超时取消（把 `execute_at` 提前） | ✅ 4 秒内被 worker 执行，订单取消、库存回补 |
| 已核销订单申请退款 | ✅ 拒绝「只有已支付且未核销的订单可以退款」 |

### 9.2 并发与幂等

| 场景 | 手段 | 结果 |
|---|---|---|
| 5 用户并发抢 100 库存 | Lua + 唯一索引 | 5 单，库存 95，无重复 |
| 同一批用户再抢一次 | 已购集合 | 0 成功，提示「不能重复下单」 |
| 同一订单并发支付 | 条件更新 | 1 成功，其余 0 行回滚 |

### 9.3 数据复位

```sql
DELETE FROM tb_voucher_order WHERE voucher_id = ?;
UPDATE tb_seckill_voucher SET stock = 100 WHERE voucher_id = ?;
DELETE FROM tb_async_task;
```

```powershell
redis-cli SET seckill:stock:{id} 100
redis-cli DEL seckill:order:{id} stream.orders stream.orders.dlq
```

---

## 10. 代码结构

```
modules/order
├── controller/     VoucherOrderController（7 个接口）
├── service/        IVoucherOrderService、PaymentService、OrderCanceler、OrderRefunder
│   └── impl/       VoucherOrderServiceImpl（状态机 + 查询）
├── mapper/         VoucherMapper、SeckillVoucherMapper、VoucherOrderMapper、PayRecordMapper
├── entity/         Voucher、SeckillVoucher、VoucherOrder、PayRecord
├── dto/            OrderVO
└── enums/          SeckillKeyEnum

infrastructure/task
├── AsyncTask、IAsyncTaskService、AsyncTaskServiceImpl（抢占 + 退避 + 回收）
├── AsyncTaskWorker（@Scheduled 扫描）
├── AsyncTaskHandler（SPI）
├── CancelOrderHandler、RefundOrderHandler
└── mapper/AsyncTaskMapper

infrastructure/mq
└── VoucherOrderConsumer（消费 + 认领 Pending + 死信）
```

---

## 11. 演进路线

| 优先级 | 项 | 说明 |
|---|---|---|
| P1 | 真实支付渠道 | 微信/支付宝下单 + 异步回调验签，替换余额支付 |
| P1 | 支付幂等 token | 现在靠订单状态兜底，客户端重试缺一层保护 |
| P2 | 日终对账 | 支付流水 vs 订单 vs 券状态三方核对 |
| P2 | 退款审核 | 现在是申请即退，真实业务需要审核 |
| P2 | 充值入口 | 余额目前只能由 SQL 或注册赠送 |
| P3 | 任务表归档 | 成功任务会一直留着，应定期归档 |
| P3 | 核销方校验 | 当前是用户自助核销，真实场景应校验商家身份 |
| P3 | 订单页倒计时 | 只有状态文案，没有「还剩 X 分钟」 |
