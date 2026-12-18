# 项目目录结构

> 最后核对：2026-12-13

> 本文说明 `com.xiangli` 的包结构与分层约定。
> 重构前的备份在 `_backup-restructure-*` 目录，恢复方法见文末。

---

## 1. 总览

```
com.xiangli
├── XiangliApplication.java        启动类，@MapperScan 在这里声明各模块的 mapper 包
├── common/                        与业务无关的通用能力
├── config/                        Spring 配置（线程池、Redis、MyBatis、MVC、拦截器注册）
├── infrastructure/                技术基础设施（外部 API、消息、异步任务）
└── modules/                       业务模块，按领域垂直切分
```

一句话原则：**`modules` 之间不互相 import 具体实现，只能通过对方的 service 接口调用；`common` 和 `infrastructure` 被所有模块依赖，反过来不行。**

---

## 2. common：通用能力

```
common
├── result/        Result、ScrollResult           统一响应体
├── exception/     WebExceptionAdvice             全局异常处理
├── constant/      RedisConstants、SystemConstants、RegexPatterns
├── context/       UserHolder                     ThreadLocal 用户上下文
├── util/          RegexUtils、PasswordEncoder
├── lock/          ILock、SimpleRedisLock         分布式锁抽象
├── cache/         CacheClient、RedisData         缓存穿透/雪崩的通用封装
├── id/            RedisIdWorker                  全局 ID 生成器
└── interceptor/   LoginInterceptor、RefreshTokenInterceptor
```

这些类都有同一个特征：**它们不依赖任何业务模块**。一旦某个「工具类」开始 import `modules.*.entity`，它就该搬进对应模块。

---

## 3. modules：业务模块

每个模块内部是同一套分层：

```
modules/<模块>
├── controller/     HTTP 入口，只做参数校验 + 调用 service
├── service/        接口
│   └── impl/       实现（含事务边界）
├── mapper/         MyBatis-Plus Mapper
├── entity/         数据库实体
├── dto/            出入参（表单、VO）
└── enums/          该模块独有的枚举（目前只有 order 有）
```

| 模块 | 职责 | 关键类 |
|---|---|---|
| `user` | 登录、验证码、签到、个人资料 | `UserController`、`UserServiceImpl` |
| `shop` | 店铺、店铺类型、高德同步、图片上传 | `ShopServiceImpl`、`ShopSyncServiceImpl` |
| `content` | 探店笔记、笔记评论、店铺评价 | `BlogServiceImpl`、`BlogCommentsServiceImpl` |
| `social` | 关注/粉丝、共同关注 | `FollowServiceImpl` |
| `order` | 优惠券、秒杀、订单状态机 | `VoucherOrderServiceImpl`、`OrderCanceler`、`OrderRefunder` |
| `ai` | AI 对话、笔记草稿、店铺点评摘要 | `AiChatOrchestrator`、`AiDraftService`、`AiSummaryService`、`AiClient` |

## 3.1 ai 模块（阶段 4 拆分后）

````
modules/ai
├── controller/            AiController（URL 与返回结构未变）
├── service/IAiService     对外接口（未改）
├── service/impl/AiServiceImpl   薄门面：只做委托
├── chat/
│   ├── AiChatOrchestrator     准备上下文 → 执行 Agent → 组装回复
│   ├── AiConversationSupport  历史清洗、会话记忆读取
│   └── AiReplyAssembler       链接与 sources 组装
├── shop/ShopSearchQuery          店铺筛选和排序规则
├── retrieval/AiRetrievalService  区域和品类提取、关键词查询、品类兜底、语义补位
├── prompt/AiPromptFactory        全部 prompt 文本与评分换算
├── draft/AiDraftService          笔记草稿生成与解析
├── summary/AiSummaryService      评价摘要、缓存
├── dto/BlogDraftOutput           Spring AI Structured Output 草稿响应
├── dto/ShopAiSummaryOutput       Spring AI Structured Output 摘要响应
├── agent/                        AgentLoopFlow / TracedToolCallingManager / AgentTrace
├── memory/                       会话记忆
├── embedding/                    向量索引
├── mcp/                          MCP 工具接入
````

`AiServiceImpl` 从 748 行降到 59 行，只保留 5 个委托方法；
`chat` 从 106 行降到 29 行（prepare / assemble 各自独立）。

模块之间的依赖（箭头表示 import）：

```
order ──> content?  否
order ──> shop?     否
content ──> user, shop, social
social  ──> user
order   ──> infrastructure.task（入队超时/退款任务）
```

跨模块只依赖 `service` 接口，不 import 对方 `service.impl`。

---

## 4. infrastructure：技术基础设施

```
infrastructure
├── amap/           高德开放平台客户端（AmapPlaceClient、AmapPlaceParser、AmapShopMapper…）
├── mq/             秒杀订单消费者 VoucherOrderConsumer（Redis Stream）
└── task/           本地消息表：AsyncTask、IAsyncTaskService、AsyncTaskServiceImpl、
                    AsyncTaskWorker、CancelOrderHandler、RefundOrderHandler
    └── mapper/     AsyncTaskMapper（单独一层，避免 @MapperScan 把接口也当成 mapper）
```

`task/mapper` 这个多出来的子包是有原因的：`@MapperScan` 会把包下**所有接口**注册成 Mapper，
如果 `IAsyncTaskService`、`AsyncTaskHandler` 和 `AsyncTaskMapper` 混在一个包里，
启动时会报 `expected single matching bean but found 2`。

---

## 5. config：Spring 配置

| 类 | 作用 |
|---|---|
| `RedisConfig` | RedisTemplate 序列化、Redisson 客户端 |
| `MybatisConfig` | 分页插件 |
| `MvcConfig` | 注册两个拦截器、静态资源映射 |
| `SeckillExecutorConfig` / `SeckillProperties` | 秒杀消费线程池与参数 |
| `CacheExecutorConfig` / `FeedPushConfig` | 缓存重建线程池、粉丝推送线程池 |

配置类只做「组装 Bean」，不写业务。

---

## 6. 依赖方向

```
controller ──> service ──> mapper ──> entity
                  │
                  ├──> common.*
                  └──> infrastructure.*

modules.* ──✗──> modules.*.service.impl     （只允许依赖对方的 service 接口）
common.*  ──✗──> modules.*                  （通用层不能依赖业务）
```

---

## 7. 重构过程与回滚

重构只做了一件事：**移动文件 + 改 package/import**，没有改任何业务逻辑。

执行脚本（可复现）：

```powershell
# 1) 按清单移动文件并重写包名/引用
pwsh -File tools/restructure-packages.ps1

# 2) 补全「原来同包、现在跨包」的 import
pwsh -File tools/add-missing-imports.ps1
```

验证：

```powershell
mvn clean compile          # 主代码 + 测试代码都要能编译
mvn -DskipTests test-compile
```

回滚（整目录替换，最稳妥）：

```powershell
$bak = Get-ChildItem . -Directory -Filter '_backup-restructure-*' | Sort-Object Name -Descending | Select-Object -First 1
Remove-Item xiangli\src -Recurse -Force
Copy-Item (Join-Path $bak.FullName 'src') xiangli\src -Recurse
Copy-Item (Join-Path $bak.FullName 'pom.xml') xiangli\pom.xml -Force
mvn -f xiangli\pom.xml clean compile
```

> 备份目录里还留着重构前的 `src` 与 `pom.xml`，确认新结构稳定后可以删掉。

---

## 8. 这次重构踩过的坑

> 重构只做「移动 + 改包名」，但会暴露一些原本被包结构掩盖的问题。
> 这里只记录**重构本身**引起的坑；模块设计层面的坑（Mapper 扫描、循环依赖等）
> 统一收敛在 [订单模块设计 §8](order-and-async-task.md)。

### 8.1 重构直接引起的

| 坑 | 现象 | 处理 |
|---|---|---|
| 同包免 import | 移到不同包后大量 `找不到符号` | `add-missing-imports.ps1` 按引用补 import |
| MyBatis XML 的 namespace / resultType | `/voucher/list/{shopId}` 报 `Invalid bound statement` | 同步改 `VoucherMapper.xml` |
| `type-aliases-package` | 实体别名找不到 | 改成五个模块 entity 包 + task 包的逗号列表 |
| 测试代码 | `mvn spring-boot:run` 会顺带编译 `src/test`，报旧包不存在 | 测试类一并迁移 |
| `target/classes` 残留旧包 | 旧 class 仍在 classpath | `mvn clean compile` |

### 8.2 重构暴露出来的设计问题

| 问题 | 为什么会在这里暴露 | 详见 |
|---|---|---|
| `@MapperScan` 误扫非 Mapper 接口 | 拆包后 `AsyncTaskMapper` 与 `IAsyncTaskService` 同居一包，扫描器把接口全注册成 Mapper，启动报 `found 2` | [§8.3](order-and-async-task.md) |
| 循环依赖 | 模块间依赖变清晰后，`Order → AsyncTask → Handler → Order` 的环才显形 | [§8.4](order-and-async-task.md) |
