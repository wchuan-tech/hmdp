# 项目流程图（附代码位置）

> 最后核对：2026-12-13
> 说明：每张图的节点编号（`A1`、`S2`…）对应图下的「代码位置」表；
> `类#方法` 可直接在 IDE 里全局搜索，路径相对 `xiangli/src/main/java/`。
> 图用 Mermaid 编写，GitHub、IDEA Markdown 预览、Typora 都能直接渲染。

---

## 0. 全局架构：一次请求经过哪些层

```mermaid
flowchart LR
    subgraph 前端["前端（无构建）"]
        FE["app.js<br/>hash 路由 + fetch"]
    end

    subgraph 边缘["nginx"]
        NG["preview.conf :8089<br/>/ → html/xiangli<br/>/api → 127.0.0.1:8082<br/>/imgs → 静态图片"]
    end

    subgraph 应用["Spring Boot 应用"]
        MVC["DispatcherServlet"]
        INT["RefreshTokenInterceptor<br/>LoginInterceptor"]
        CTRL["Controller"]
        SVC["Service"]
        MQ["Redis Stream 消费者<br/>VoucherOrderConsumer"]
        TASK["异步任务扫描<br/>AsyncTaskWorker"]
    end

    subgraph 存储["存储"]
        DB[("MySQL 8.4<br/>tb_* 业务表")]
        RD[("Redis 7<br/>缓存 / 登录态 / Stream / 锁")]
    end

    FE --> NG --> MVC --> INT --> CTRL --> SVC
    SVC --> DB
    SVC --> RD
    RD -.-> MQ -.-> DB
    TASK -.-> DB
```

| 节点 | 代码位置 | 说明 |
|---|---|---|
| FE | `nginx-1.18.0/html/xiangli/js/app.js` | 单文件前端，`API = '/api'`，hash 路由 |
| NG | `nginx-1.18.0/conf/preview.conf` | `/api` 反代到 8082，`/imgs` 直出图片 |
| INT | `config/MvcConfig#addInterceptors` | 先 `RefreshTokenInterceptor`（order=0），再 `LoginInterceptor`（order=1） |
| CTRL | `modules/**/controller/*.java` | 只做参数校验 + 调 service |
| SVC | `modules/**/service/impl/*.java` | 事务边界在这里 |
| MQ | `infrastructure/mq/VoucherOrderConsumer` | 秒杀异步落库 |
| TASK | `infrastructure/task/AsyncTaskWorker#scan` | 本地消息表扫描 |

**拦截器放行名单**（`MvcConfig#addInterceptors`）：`/actuator/**`、`/error`、`/user/code`、`/user/login`、
`/blog/hot`、`/blog-comments/of/blog/**`、`/shop-comments/of/shop/**`、`/shop/**`、`/shop-type/**`、
`/upload/**`、`/voucher/**`、`/ai/**`。

---

## 1. 登录与鉴权

```mermaid
flowchart TD
    A1["POST /user/code<br/>phone"] --> A2["UserController#sendCode"]
    A2 --> A3["UserServiceImpl#sendCode<br/>随机 6 位验证码"]
    A3 --> A4[("Redis<br/>login:code:{phone}<br/>TTL 2 分钟")]

    B1["POST /user/login<br/>phone + code"] --> B2["UserController#login"]
    B2 --> B3["UserServiceImpl#login<br/>比对 Redis 验证码"]
    B3 -->|不一致| B4["Result.fail 验证码错误"]
    B3 -->|一致| B5["按手机号查/建 tb_user"]
    B5 --> B6["UUID token → Redis HASH<br/>login:token:{token}<br/>TTL 36000 分钟"]
    B6 --> B7["返回 token"]

    B7 --> C1["前端 localStorage.setItem('xl_token')"]
    C1 --> C2["后续请求带 authorization 头"]
    C2 --> C3["RefreshTokenInterceptor#preHandle<br/>读 HASH → UserHolder → expire 续期"]
    C3 --> C4{"UserHolder 有用户?"}
    C4 -->|否| C5["LoginInterceptor<br/>返回 401"]
    C4 -->|是| C6["进入 Controller"]
    C3 -->|token 为空| C6
```

| 节点 | 代码位置 | 说明 |
|---|---|---|
| A1/A2 | `modules/user/controller/UserController#sendCode` | `GET /user/code` |
| A3 | `modules/user/service/impl/UserServiceImpl#sendCode` | 真实短信服务未接，验证码只打日志 |
| A4 | `common/constant/RedisConstants` | `LOGIN_CODE_KEY`、`LOGIN_CODE_TTL=2min` |
| B2 | `modules/user/controller/UserController#login` | `POST /user/login` |
| B3 | `modules/user/service/impl/UserServiceImpl#login` | 校验 `login:code:{phone}` |
| B5/B6 | `UserServiceImpl#login` | 新用户自动注册；HASH 字段 id/nickName/icon |
| C3 | `common/interceptor/RefreshTokenInterceptor#preHandle` | 刷新有效期，`UserHolder` 存 ThreadLocal |
| C5 | `common/interceptor/LoginInterceptor#preHandle` | 无用户直接 401 |
| 放行名单 | `config/MvcConfig#addInterceptors` | 见第 0 节 |

---

## 2. 店铺详情与多级缓存

```mermaid
flowchart TD
    A1["GET /shop/{id}"] --> A2["ShopController#queryShopById"]
    A2 --> A3["ShopServiceImpl#queryById"]
    A3 --> A4["CacheClient#queryWithPassThrough"]
    A4 --> A5[("Redis 读 cache:shop:{id}")]

    A5 -->|命中 JSON| A6["反序列化返回"]
    A5 -->|命中空串| A7["返回 null，不查库<br/>（空值缓存 2 分钟）"]
    A5 -->|未命中| A8["ShopMapper.selectById"]
    A8 -->|查到| A9["写缓存 1800s 并返回"]
    A8 -->|没查到| A10["写空串 cache:shop:{id}<br/>TTL 2 分钟，防穿透"]

    A6 --> B1["Controller 包 Result.ok"]
    A9 --> B1

    C1["POST /shop<br/>更新店铺"] --> C2["ShopServiceImpl#update"]
    C2 --> C3["先 updateById 落库"]
    C3 --> C4["再 delete cache:shop:{id}<br/>（先更新库再删缓存）"]
```

| 节点 | 代码位置 | 说明 |
|---|---|---|
| A2 | `modules/shop/controller/ShopController#queryShopById` | |
| A3 | `modules/shop/service/impl/ShopServiceImpl#queryById` | |
| A4 | `common/cache/CacheClient#queryWithPassThrough` | Cache Aside + 空值缓存 |
| A8 | `modules/shop/mapper/ShopMapper#selectById` | MyBatis-Plus |
| A9/A10 | `CacheClient#queryWithPassThrough` | `CACHE_SHOP_TTL=30min`、`CACHE_NULL_TTL=2min` |
| C2-C4 | `ShopServiceImpl#update` | 更新库后删缓存，避免旧值回填 |
| 首页分页 | `ShopController#queryShopByType` / `#queryShopByName` | 游标 `lastId` + `size=5`，对应前端 `loadShops` |

> 缓存击穿的工具 `CacheClient#queryWithLogicalExpire` 已实现，但当前店铺详情走的是
> **穿透 + 空值缓存**；逻辑过期用于需要「旧值兜底」的场景，接入时改这一处即可。

---

## 3. 秒杀下单（核心链路）

```mermaid
flowchart TD
    A1["POST /voucher-order/seckill/{voucherId}"] --> A2["VoucherOrderController#seckillVoucher"]
    A2 --> A3["VoucherOrderServiceImpl#seckillVoucher<br/>RedisIdWorker 生成订单号"]
    A3 --> A4["执行 seckill.lua<br/>KEYS=[] ARGV=voucherId,userId,orderId"]
    A4 --> A5[("seckill:stock:{id}")]
    A4 --> A6[("seckill:order:{id}<br/>已下单用户 SET")]
    A4 --> A7[("stream.orders<br/>XADD 一条订单消息")]

    A4 -->|返回 0| A8["Result.ok(orderId 字符串)"]
    A4 -->|返回 1| A9["Result.fail 库存不足"]
    A4 -->|返回 2| A10["Result.fail 不能重复下单"]

    A7 -.-> B1["VoucherOrderConsumer#start<br/>按 consumer-threads 起 N 个 poller"]
    B1 --> B2["VoucherOrderStreamPoller#run<br/>XREADGROUP > 读新消息"]
    B2 --> B3["VoucherOrderMessageHandler#consume<br/>Map → VoucherOrder"]
    B3 --> B4["#handleVoucherOrder<br/>Redisson 锁 lock:order:{userId}"]
    B4 --> B5["IVoucherOrderService#createVoucherOrder<br/>@Transactional"]
    B5 --> B6["① 查 (user_id,voucher_id) 是否已存在"]
    B6 -->|已存在| B7["直接 return（幂等）"]
    B6 -->|不存在| B8["② stock=stock-1 WHERE stock>0"]
    B8 --> B9["③ insert tb_voucher_order"]
    B9 --> B10["④ 入队 CANCEL_ORDER<br/>延迟 timeout-minutes"]
    B7 --> C1["ACK"]
    B10 --> C1

    B3 -->|DuplicateKeyException| C1
    B3 -->|其他异常| C2["不 ACK，留在 PEL"]
    C2 -.-> D1["PendingMessageRecovery#claimIdlePending<br/>空闲 ≥ claim-min-idle 则 XCLAIM"]
    D1 -->|投递次数 ≥ max-delivery| D2["DeadLetterQueue#deadLetter<br/>先写 DLQ，再 ACK + DEL"]
    D1 -->|未超限| B3
```

| 节点 | 代码位置 | 说明 |
|---|---|---|
| A2 | `modules/order/controller/VoucherOrderController#seckillVoucher` | `POST /voucher-order/seckill/{id}` |
| A3 | `modules/order/service/impl/VoucherOrderServiceImpl#seckillVoucher` | 生成 18 位订单号，按字符串返回 |
| A4 | `src/main/resources/seckill.lua` | 库存判断 → 一人一单判断 → DECR → SADD → XADD，全程原子 |
| A5/A6/A7 | `modules/order/enums/SeckillKeyEnum` | `seckill:stock:{}`、`seckill:order:{}`、`stream.orders` |
| B1 | `infrastructure/mq/VoucherOrderConsumer#start` | `@PostConstruct`，创建消费组 + 起线程 |
| B2 | `infrastructure/mq/VoucherOrderStreamPoller#run` | 只读 `>`；循环空隙按 `claim-interval-ms` 触发认领 |
| B3 | `infrastructure/mq/VoucherOrderMessageHandler#consume` | 成功 ACK / 重复键 ACK / 其他异常不 ACK |
| B4 | `VoucherOrderMessageHandler#handleVoucherOrder` | `tryLock(lock-wait-seconds)`，看门狗续期 |
| B5-B10 | `VoucherOrderServiceImpl#createVoucherOrder` | 幂等 + 乐观扣减 + 落库 + 延迟取消任务 |
| D1 | `infrastructure/mq/PendingMessageRecovery#claimIdlePending` | XPENDING 筛空闲 → XCLAIM |
| D2 | `infrastructure/mq/DeadLetterQueue#deadLetter` | SETNX 选主，先写 DLQ 成功后 ACK + DEL |
| 启动回捞 | `PendingMessageRecovery#recoverOwnPending` | 读 `0`，补自己上次没 ACK 的消息 |
| 组管理 | `infrastructure/mq/StreamGroupManager#ensureReady` | BUSYGROUP 视为就绪，NOGROUP 重建 |

---

## 4. 订单状态机与超时/退款

```mermaid
stateDiagram-v2
    [*] --> 待支付: 秒杀下单 createVoucherOrder
    待支付 --> 已支付: PaymentService.pay 扣余额并记流水
    待支付 --> 已取消: OrderCanceler.cancel 回补库存
    待支付 --> 已取消: CANCEL_ORDER 超时任务
    已支付 --> 已使用: 核销 useOrder
    已支付 --> 退款中: 申请退款
    退款中 --> 已退款: RefundOrderHandler 调 OrderRefunder.refund
    已取消 --> [*]
    已使用 --> [*]
    已退款 --> [*]
```

| 状态 | 常量 | 代码位置 |
|---|---|---|
| 待支付 | `STATUS_UNPAID=1` | `modules/order/entity/VoucherOrder` |
| 已支付 | `STATUS_PAID=2` | 同上 |
| 已使用 | `STATUS_USED=3` | 同上 |
| 已取消 | `STATUS_CANCELED=4` | 同上 |
| 退款中 | `STATUS_REFUNDING=5` | 同上 |
| 已退款 | `STATUS_REFUNDED=6` | 同上 |

| 动作 | 代码位置 | 关键点 |
|---|---|---|
| 支付 | `modules/order/service/PaymentService#pay` | 条件更新 `status=1 → 2`，同一事务扣余额 + 写 `tb_pay_record` |
| 取消 | `modules/order/service/OrderCanceler#cancel` | 条件更新 `1 → 4`，回补 DB 与 Redis 库存，只成功一次 |
| 超时取消 | `infrastructure/task/CancelOrderHandler` | 由 `CANCEL_ORDER` 任务触发，最终调 `OrderCanceler#cancel` |
| 退款 | `infrastructure/task/RefundOrderHandler` → `modules/order/service/OrderRefunder#refund` | `5 → 6`，退款流水与库存回补 |
| 余额 | `modules/user/service/impl/UserServiceImpl#balance` | 单独查库，不读登录态 HASH |

---

## 5. 内容：发布、Feed 推送、点赞、评论

```mermaid
flowchart TD
    A1["POST /blog"] --> A2["BlogController#saveBlog"]
    A2 --> A3["BlogServiceImpl#saveBlog<br/>写 tb_blog"]
    A3 --> A4["feedPushExecutor 异步"]
    A4 --> A5["BlogServiceImpl#pushToFollowers<br/>查 fans → ZADD feed:{fanId}"]

    B1["GET /blog/of/follow<br/>lastId + offset"] --> B2["BlogServiceImpl#queryBlogOfFollow"]
    B2 --> B3[("ZSet feed:{userId}<br/>score=时间戳")]
    B3 --> B4["按 lastId/offset 取一页 blogId"]
    B4 --> B5["批量查 tb_blog 组装"]

    C1["PUT/POST /blog/like/{id}"] --> C2["BlogServiceImpl#likeBlog"]
    C2 --> C3["ZSet blog:liked:{id}<br/>score=点赞时间"]
    C2 --> C4["tb_blog.liked ±1"]

    D1["POST /blog-comments"] --> D2["BlogCommentsServiceImpl#saveComment<br/>楼中楼 parentId/answerId"]
    D3["GET /blog-comments/of/blog/{id}<br/>size + lastId"] --> D4["BlogCommentsServiceImpl#queryByBlogId<br/>先取一级评论，再批量带出回复"]
    D5["GET /shop-comments/of/shop/{id}"] --> D6["BlogCommentsServiceImpl#queryByShopId"]
    D7["POST /shop-comments"] --> D8["BlogCommentsServiceImpl#saveShopComment"]
```

| 节点 | 代码位置 | 说明 |
|---|---|---|
| A2 | `modules/content/controller/BlogController#saveBlog` | `POST /blog` |
| A3/A5 | `modules/content/service/impl/BlogServiceImpl#saveBlog` / `#pushToFollowers` | 推模式写粉丝收件箱 |
| B2 | `BlogServiceImpl#queryBlogOfFollow` | ZSet 倒序 + 游标 `lastId/offset` |
| C2/C4 | `BlogServiceImpl#likeBlog` | Redis ZSet 判重，DB 计数 |
| D2 | `modules/content/service/impl/BlogCommentsServiceImpl#saveComment` | |
| D4 | `BlogCommentsServiceImpl#queryByBlogId` | 一级评论按 id 倒序 + 回复 |
| D6/D8 | `BlogCommentsServiceImpl#queryByShopId` / `#saveShopComment` | 店铺评价 |
| 前端分页 | `app.js createPagedList` | 统一 `lastId` 游标与「加载更多」 |

---

## 6. AI 对话：路由、工具循环、降级

```mermaid
flowchart TD
    A1["POST /ai/chat<br/>messages + shopId + mode + conversationId"] --> A2["AiController#chat"]
    A2 --> A3["AiServiceImpl#chat"]
    A3 --> A4["AiChatOrchestrator#chat"]

    A4 --> A5["AiConversationSupport#sanitize<br/>去空/截断 500/最多 10 条"]
    A5 -->|空输入| A6["返回问候语"]
    A5 --> A7["AiIntentRouter#decide<br/>SIMPLE / AGENT / PLAN_EXECUTE"]
    A7 --> A8{"aiProperties#usable()"}
    A8 -->|无 Key| A9["DEMO_REPLY<br/>fallback=true"]
    A8 -->|有 Key| A10{"AiBulkhead#tryAcquire"}
    A10 -->|拒绝| A11["BUSY_REPLY<br/>fallback=true"]
    A10 -->|拿到| A12["prepare：取当前店 + 检索 + 语义补位<br/>AiRetrievalService + AiPromptFactory + AiReplyAssembler"]

    A12 --> A13{"route"}
    A13 -->|SIMPLE| A14["AiClient#chatMessages<br/>一次调用"]
    A13 -->|AGENT| A15["AgentLoopFlow#run"]
    A13 -->|PLAN_EXECUTE| A16["PlanExecuteFlow#run"]

    A15 --> A17["AiClient#chatWithTools"]
    A17 --> A18["框架 tool calling 循环<br/>（ChatModel 内部递归）"]
    A18 --> A19["TracedToolCallingManager#executeToolCalls<br/>钩子 A 记轨迹 / 钩子 B 限次数"]
    A19 --> A20["AiToolRegistry#toolCallbacks<br/>本地 @Tool + MCP 适配"]
    A20 --> A21[("工具查 MySQL/Redis<br/>经 AiToolBox 收集 shops")]
    A21 --> A18
    A19 -->|超限/超时| A22["AgentTrace#partialAnswer<br/>用已查数据兜底（T-01）"]

    A14 --> A23["assemble：links / sources / steps"]
    A15 --> A23
    A16 --> A23
    A22 --> A23
    A23 --> A24["AiChatMemory#addTurn<br/>仅成功回复才写"]
    A24 --> A25["ChatReply<br/>reply/fallback/links/sources/route/steps"]
```

| 节点 | 代码位置 | 说明 |
|---|---|---|
| A2 | `modules/ai/controller/AiController#chat` | `POST /ai/chat` |
| A3 | `modules/ai/service/impl/AiServiceImpl#chat` | 薄门面，委托编排器 |
| A4 | `modules/ai/chat/AiChatOrchestrator#chat` | 准备上下文 → 选路 → 执行 → 组装 |
| A5 | `modules/ai/chat/AiConversationSupport#sanitize` | |
| A7 | `modules/ai/router/AiIntentRouter#decide` | 前端 `mode` 优先，其次关键词规则 |
| A8/A10 | `modules/ai/AiProperties#usable`、`modules/ai/AiBulkhead#tryAcquire` | 舱壁满立即降级，不排队 |
| A12 | `AiChatOrchestrator#prepare` | 检索 `AiRetrievalService`、提示词 `AiPromptFactory`、链接 `AiReplyAssembler` |
| A14 | `modules/ai/AiClient#chatMessages` | 简单流程 |
| A15 | `modules/ai/agent/AgentLoopFlow#run` | 只发起一次带工具的调用，循环交给框架 |
| A17 | `modules/ai/AiClient#chatWithTools` | 打开 `internalToolExecutionEnabled` |
| A19 | `modules/ai/agent/TracedToolCallingManager#executeToolCalls` | 单例，状态全在 `ToolContext` |
| A20 | `modules/ai/agent/AiToolRegistry#toolCallbacks` | 本地工具 + MCP（`McpToolProvider` 懒加载） |
| A21 | `modules/ai/agent/AiToolBox` | 工具把 `Shop` 塞进 `trace.shops()` |
| A22 | `modules/ai/agent/AgentTrace#partialAnswer` | 超限/超时不再丢已查数据 |
| A23 | `AiChatOrchestrator#assemble` / `AiReplyAssembler` | 链接只来自真实记录 |
| A24 | `AiChatOrchestrator#remember` | 降级回复不写记忆 |

**AI 的另外两条支线**：

| 能力 | 入口 | 代码位置 |
|---|---|---|
| 笔记草稿 | `POST /ai/blog/draft` | `AiController#draftBlog` → `modules/ai/draft/AiDraftService#draftBlog` |
| 店铺摘要 | `GET /ai/shop/{id}/summary` | `AiController#summarizeShop` → `modules/ai/summary/AiSummaryService#summarizeShop`，缓存 `ai:shop:summary:{id}` |
| 向量重建 | `POST /ai/admin/reindex` | `AiController#reindex` → `modules/ai/embedding/ShopVectorIndexer#rebuild`，`XIANGLI_REINDEX_TOKEN` 可选鉴权 |

---

## 7. 高德同步与图片下载

```mermaid
flowchart TD
    A1["POST /shop/sync<br/>X-Sync-Token"] --> A2["ShopSyncController#sync<br/>token 非空才校验"]
    A2 --> A3["ShopSyncServiceImpl#sync"]
    A3 --> A4{"properties.key 为空?"}
    A4 -->|是| A5["抛错：未配置高德 Key"]
    A4 -->|否| A6["读 tb_shop_type 分类"]
    A6 --> A7["逐分类 AmapPlaceClient#search<br/>keyword + city，间隔 request-interval"]
    A7 --> A8["AmapPlaceParser#parse<br/>POI JSON → List&lt;AmapPoi&gt;"]
    A8 --> A9["AmapShopMapper#toShop<br/>字段映射 + 清洗"]
    A9 --> A10{"同名去重<br/>perType 上限"}
    A10 -->|重复| A11["skipped++"]
    A10 -->|新店| A12["clearOld 时先清旧数据"]
    A12 --> A13["批量 insert tb_shop"]
    A13 --> A14{"downloadImages?"}
    A14 -->|是| A15["ShopImageDownloader#download<br/>6 线程下 imgs/shops/"]
    A14 -->|否| A16["ShopSyncResult 汇总"]
    A15 --> A16
```

| 节点 | 代码位置 | 说明 |
|---|---|---|
| A2 | `modules/shop/controller/ShopSyncController#sync` | 路径在 `/shop/**` 免登录名单里，靠 token 保护 |
| 启动校验 | `config/ProdGuard#afterPropertiesSet` | prod 下 token 为空或短于 16 位直接启动失败 |
| A3 | `modules/shop/service/impl/ShopSyncServiceImpl#sync` | 支持 dryRun、perType、clearOld、downloadImages |
| A7 | `infrastructure/amap/AmapPlaceClient#search` | RestClient + 超时控制 |
| A8 | `infrastructure/amap/AmapPlaceParser#parse` | |
| A9 | `infrastructure/amap/AmapShopMapper#toShop` | |
| A15 | `infrastructure/amap/ShopImageDownloader#download` | 允许 jpg/jpeg/png/webp/gif，单文件 ≥1KB |
| 图片上传 | `modules/shop/controller/UploadController#uploadImage` | 写 `xiangli.upload-dir/blogs/d1/d2/uuid.ext` |
| 静态访问 | `nginx-1.18.0/conf/preview.conf` | `/imgs/` 直出，路径与 DB 里存的 `/imgs/...` 一致 |

---

## 8. 异步任务（本地消息表）

```mermaid
flowchart TD
    A1["业务代码 enqueue(type,bizKey,payload,delay)"] --> A2["AsyncTaskServiceImpl#enqueue"]
    A2 --> A3[("tb_async_task<br/>status=0 WAITING<br/>execute_at=now+delay")]

    B1["AsyncTaskWorker#scan<br/>@Scheduled fixedDelay"] --> B2{"CAS running?"}
    B2 -->|已在跑| B3["本轮跳过"]
    B2 -->|拿到| B4["AsyncTaskServiceImpl#runDueTasks(50)"]
    B4 --> B5["recycleStuckTasks<br/>RUNNING 超 5 分钟回收"]
    B5 --> B6["查 status=0 且 execute_at<=now"]
    B6 --> B7["CAS 抢占 status=0 → 3 RUNNING"]
    B7 -->|抢不到| B8["跳过，别的实例在做"]
    B7 -->|抢到| B9["按 type 找 AsyncTaskHandler"]
    B9 --> B10{"handle 成功?"}
    B10 -->|是| B11["status=1 SUCCESS"]
    B10 -->|否| B12["retry_count+1<br/>未超 5 次重新排队"]
    B12 -->|超过 5 次| B13["status=2 FAILED"]
```

| 节点 | 代码位置 | 说明 |
|---|---|---|
| A2 | `infrastructure/task/AsyncTaskServiceImpl#enqueue` | 与业务同事务写入，订单提交它才提交 |
| A3 | `infrastructure/task/AsyncTask` | `STATUS_WAITING=0 / SUCCESS=1 / FAILED=2 / RUNNING=3` |
| B1 | `infrastructure/task/AsyncTaskWorker#scan` | `xiangli.async-task.scan-interval-ms`，默认 2s |
| B4 | `AsyncTaskServiceImpl#runDueTasks` | 单实例本地 CAS 防重入，多实例靠 DB 状态抢占 |
| B9 | `infrastructure/task/AsyncTaskHandler` | 实现类：`CancelOrderHandler`、`RefundOrderHandler` |
| B11-B13 | `AsyncTaskServiceImpl#runDueTasks` | 失败重试上限 `MAX_RETRY=5`，卡住回收 `STUCK_MINUTES=5` |

**注册方式**：`AsyncTaskServiceImpl#<init>` 把所有 `AsyncTaskHandler` 按 `type()` 放进 map；
启动日志会打印 `异步任务处理器已注册：[CANCEL_ORDER, REFUND_ORDER]`。

---

## 9. 维护约定

1. 新增/移动类时，同步改对应表格里的 `类#方法`——这是这份文档唯一的「真相」；
2. 图里只画**决策点与跨组件调用**，不画 getter/日志这种细节；
3. 改秒杀 Lua 的 key 前缀时，`seckill.lua` 与 `SeckillKeyEnum` 必须一起改（脚本里写死了前缀）；
4. 本文件与 `docs/project-structure.md` 的分工：这里讲**行为流程**，那里讲**代码分层**。
5. 改完图后重新生成 HTML 预览：`node tools/e2e/render-flows.js`（用 `tools/e2e` 里的 mermaid-cli + 本机 Edge；`pptr.json` 里的浏览器路径按机器改）。`docs/flows.html` 是生成物，不要手改。
