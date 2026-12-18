# 巷里 · Xiangli

本地生活探店平台：附近店铺、探店笔记、关注/签到、优惠券秒杀。
后端 Spring Boot 3 + MyBatis-Plus + MySQL + Redis（Redisson、Lua 秒杀、GEO 附近店铺），
前端为无框架单页应用，由 nginx 托管在 `:8080`，`/api` 反代到后端的 `:8081`。

- 后端模块：`xiangli/`（包名 `com.xiangli`，artifactId `xiangli`），启动 `cd xiangli && mvn spring-boot:run`
- 数据库：`xiangli`（14 张表，建表脚本 `xiangli/src/main/resources/db/xiangli.sql`）
- 前端：`nginx-1.18.0/html/xiangli/`（nginx root），上传图片落在 `html/xiangli/imgs/`
- 高德 Key：环境变量 `XIANGLI_AMAP_KEY`，或仓库根目录的 `xiangli-amap-key.yaml`

> 命名说明：项目原名 `hmdp`，现统一为「巷里」(xiangli)。仓库根目录仍叫 `hmdp`，
> `application.yaml` 里两处绝对路径（高德 Key 文件、图片上传目录）依赖这个目录名。

## 项目结构

按「模块化分层」组织：通用能力放 `common`，技术设施放 `infrastructure`，
业务按领域切成 `modules/{user,shop,content,social,order,ai}`，每个模块内部再分
`controller / service / mapper / entity / dto`。

- 文档：[docs/project-structure.md](docs/project-structure.md)（含依赖方向约定、重构踩坑与回滚步骤）
- 重构脚本：`tools/restructure-packages.ps1`、`tools/add-missing-imports.ps1`
- 备份：`_backup-restructure-*`（重构前的 `src` 与 `pom.xml`）

## 店铺数据同步

调用高德 Web 服务 API 拉取真实店铺，并按城市整体重建 `tb_shop`，
同时重建 Redis GEO 索引、清理店铺缓存。

- 文档：[docs/shop-sync.md](docs/shop-sync.md)
- 触发接口：`POST /shop/sync`（支持 `dryRun` 演练）
- 代码入口：`com.xiangli.api` / `com.xiangli.modules.shop.service.impl.ShopSyncServiceImpl`

## 业务数据重构

店铺 id 变化后，博客/评论/关注/用户详情/签到/优惠券/秒杀券/订单可一键重建，
同时重建 Redis 点赞、关注、Feed、签到和秒杀库存：

- 文档：[docs/database-refactor.md](docs/database-refactor.md)
- 脚本：`tools/rebuild-business-data.ps1`
- SQL：`tools/sql/rebuild-business-data.sql`

## 全表 ID 重编号

所有带 `id` 的表统一从 1 连续递增，外键、评论自引用、Redis 索引和登录 token 同步改写：

- 文档：[docs/id-renumber.md](docs/id-renumber.md)
- 脚本：`tools/renumber-all-ids.ps1`
- SQL：`tools/sql/renumber-all-ids.sql`

## 表结构加固

补齐关注/签到唯一约束、博客/评论/优惠券/订单查询索引，并修正 `UserInfo` 的
主键策略与 `level` 类型：

- 文档：[docs/schema-hardening.md](docs/schema-hardening.md)
- SQL：`tools/sql/harden-schema.sql`

## 数据量级放大与优化

把库从 4 千行灌到 120 万行，按「实测崩了才改」的顺序做了三轮优化：
先修关注/粉丝全量拉取与缓存 TTL，再把列表接口全面改成游标分页，
最后清掉发笔记推送、评论列表、共同关注、GEO 重建这四处无上限的批量操作：

- 文档：[docs/data-scale-up.md](docs/data-scale-up.md)（含每项的 `EXPLAIN ANALYZE` 前后对比）
- 造数脚本：[tools/sql/seed-business-data.sql](tools/sql/seed-business-data.sql)（幂等、量级可调）
- 数据画像：[tools/sql/seed-profile.md](tools/sql/seed-profile.md)（每张表的造数规则与四处已知失真）
- 新增接口：`POST /shop/geo/rebuild`（按库中坐标分批重建 GEO 索引）
- 接口变更：列表接口统一为 `size` + `lastId` 游标；`GET /follow/fans|follows/{id}` 返回 `{records, hasMore, nextCursor}`
- 性能：深分页 279 ms → 1.8 ms；发笔记推送 10 万粉丝由同步阻塞改为异步（接口 65 ms 返回）

## QPS 实测

恒定并发 + 稳态窗口 + 多轮取中位，测出单机可持续吞吐，并给出生产环境的外推依据：

- 文档：[docs/qps-benchmark.md](docs/qps-benchmark.md)
- 实测：**3,400~3,600 QPS**（100~400 并发，p99 55~200 ms，整机 CPU 90%）
- 成本：每请求约 **1.8 ms CPU**；应用独占 10~12 核时预期 **7,000~10,000 QPS**
- 脚本：`jmeter/qps-ladder.ps1`（支持 `-Warmup` 丢弃 JIT 阶段）
- 结论：并发从 100 加到 800，吞吐只涨 1%、延迟翻 7 倍 —— 100 并发即为最佳工作点

## 自动化测试

测试分层、用例清单、执行数据与覆盖率见 **[docs/testing.md](docs/testing.md)**（含回归 3 轮记录）。

各业务链路的流程图（登录 / 缓存 / 秒杀 / 订单状态机 / 内容 / AI / 同步 / 异步任务）见 **[docs/flows.md](docs/flows.md)**，每张图都标注了对应的类和方法。

```powershell
mvn test                                   # 全量（22 个用例，约 35 秒）
mvn test -Dtest=OrderStateMachineTest      # 只跑订单状态机
```

| 测试类 | 用例数 | 说明 |
|---|---:|---|
| `OrderStateMachineTest` | 10 | 订单 6 状态迁移、余额扣减、库存回补、并发幂等 |
| `AmapPlaceParserTest` / `AmapShopMapperTest` | 7 | 高德 POI 解析与字段映射 |

集成测试跑在独立库 `xiangli_test`（由 Flyway 建表）+ 本机 Redis 上（容器化用例见 docs/testing.md），
数据用固定 id `990001`，每个用例前后自动清理，不影响开发库。
## Docker Compose 部署

一条命令起完整环境：MySQL 8.4 + Redis 7.4 + 应用 + Nginx，不依赖本机已装的中间件。

```powershell
pwsh -File docker\build.ps1        # 宿主构建 jar + 构建镜像 + 启动
docker compose ps                  # 查看状态
docker compose logs -f app         # 应用日志
docker compose down                # 停止（保留数据卷）
```

| 服务 | 宿主机端口 | 说明 |
|---|---:|---|
| `nginx` | **8089** | 前端 + `/api` 反代 |
| `app` | **8082** | Spring Boot |
| `mysql` | **13306** | 避开本机 3306 |
| `redis` | **16379** | 避开本机 6379 |

**实测结果**（本机验证）：

| 检查 | 结果 |
|---|---|
| `docker compose ps` | 4 个容器全部 Up，app / mysql / redis 均 healthy |
| `/actuator/health` | 200，`ai mode=fallback`（未配 Key 时正确降级） |
| `http://127.0.0.1:8089/` | 200，前端页面正常 |
| `http://127.0.0.1:8089/api/shop/1` | 200，nginx 反代到 app 通 |
| 容器内数据库 | **17 张表**，`flyway_schema_history` 记录 V1 baseline |
| 资源占用 | app 548 MB / mysql 457 MB / redis 6 MB / nginx 12 MB |

踩过的 4 个坑（详见文档）：容器内端口要用 `SERVER_PORT` 覆盖（默认 8081）、
空的 `DEEPSEEK_API_KEY` 会让 Spring AI 启动失败（要整条变量不传）、
国内镜像站拉不到 `eclipse-temurin`（改用 MCR 基础镜像 + 宿主构建）、
首次启动库是空的（Flyway 只建表）。

- 密钥通过环境变量注入（`DEEPSEEK_API_KEY`、`XIANGLI_AMAP_KEY`），见 `.env.example`
- 文档：[docs/docker.md](docs/docker.md)
## 数据库版本管理（Flyway）

表结构变更由 Flyway 管理，脚本在 `src/main/resources/db/migration/`，应用启动时自动执行：

- **新环境**：依次执行 `V1__baseline.sql`、`V2__...`，一次建出完整 schema
- **已有环境**：schema 非空时直接打基线（记为 V1），不重建表、不动数据
- 约定：已执行的脚本不再修改（checksum 校验），新变更一律新增 `V2__xxx.sql`
- 说明：[db/migration/README.md](xiangli/src/main/resources/db/migration/README.md)
- 当前基线：V1，16 张表 + 索引（含 `tb_user.balance`、`tb_pay_record`、`tb_async_task`）
## 可观测性（Actuator）

接入 Spring Boot Actuator，只暴露最小集合的运维端点：

- `GET /actuator/health` — DB / Redis / AI 配置 / 磁盘，返回每个组件的状态与详情
- `GET /actuator/info` — 应用名、描述、Java 版本
- `GET /actuator/metrics` — HTTP QPS/RT、Hikari 连接池、JVM、Tomcat 线程
- `GET /actuator/threaddump` — 线程栈，卡死时直接看
- `POST /actuator/loggers/{name}` — 运行时改日志级别，不用重启

未暴露 `env` / `beans` / `heapdump` 等敏感端点；生产建议再用
`management.server.port` 单独开端口并加网络 ACL。
## AI 能力

右下角 **AI 助手小窗**（多轮对话 + 库内检索）+ 写笔记时生成草稿 + 把店铺评价汇总成优点/槽点。
走 OpenAI 兼容协议，默认接 DeepSeek，**没配 Key 也能跑**（自动降级，接口返回 `fallback=true`）：

- 文档：[docs/ai-features.md](docs/ai-features.md)
- 接口：`POST /ai/chat`、`POST /ai/blog/draft`、`GET /ai/shop/{id}/summary`、`GET /ai/status`
- Key：只从环境变量 `DEEPSEEK_API_KEY`（兼容旧的 `XIANGLI_AI_KEY`）读取，不落配置文件、不进仓库、不回显
- 启动：`pwsh -File tools/run-with-ai-key.ps1 -Port 8082`（从用户级环境变量注入 Key 后再启动）
- 对话带库内检索：按「区域 + 品类」查库后再让模型回答，返回值带 `sources`
- 前端：悬浮球小窗聊天、写笔记页「AI 帮我写」、店铺详情「AI 点评摘要」（均为点击触发）
- **单 Agent**：所有对话统一走带工具的 Agent（框架 tool calling 驱动），由模型自行决定是否查库；不再做意图路由
- 分流用规则判定（可解释、不额外花一次模型调用），前端可用 `mode` 强制指定；回复里带 `route` 与 `steps` 便于排查
- **对话历史**按 token 预算裁剪，默认保留最近 4 轮原文，空间足够时继续向前保留。开启服务端记忆并传入会话 ID 后可压缩更早历史，当前问题始终保留。
- **舱壁隔离**：同时调用模型上限 16，超出立刻降级（不排队），保证 AI 再忙也不占用业务接口的 Tomcat 线程
- 指标：`/actuator/metrics/xiangli.ai.inflight`、`/actuator/metrics/xiangli.ai.rejected`
- **MCP 外部工具**：可选接入外部 MCP server（stdio，默认关闭），与本地工具同权；重名自动加 `mcp_` 前缀，连不上只降级
- **向量 RAG（补位）**：关键词命中不足 3 家时才做语义召回（默认关闭，需独立的 embedding 服务）；超时/失败静默跳过，召回效果未实测

## 订单与异步任务

优惠券订单从「只有下单接口」补全为完整状态机（待支付 → 已支付 → 已核销 / 已取消，
以及 退款中 → 已退款），并用一张本地消息表承载延迟任务与失败补偿，**不引入任何中间件**：

- 文档：[docs/order-and-async-task.md](docs/order-and-async-task.md)
- 接口：`GET /voucher-order/my`、`GET /voucher-order/{id}`、
  `POST /voucher-order/{id}/pay|cancel|use|refund`
- 支付：余额支付（`tb_user.balance` + `tb_pay_record` 流水），
  扣款用 `WHERE balance >= amount` 条件更新，重复支付/重复退款由状态与唯一索引双重兜底
- 幂等：所有状态迁移都是「带前置状态的条件更新」（如核销 `WHERE status=2`），不需要分布式锁
- 延迟任务：未支付 30 分钟自动取消、申请退款 10 秒后异步完成（模拟渠道回调）
- 可靠性：入队与业务同库同事务；失败按 10s/20s/40s/80s/160s 退避，超过 5 次置失败终态；
  执行中但 5 分钟没更新的任务会被回收重排

## 前端功能

- `#/shop/{id}`：店铺详情、优惠券、店铺评价（数据统一存 `tb_blog_comments`，可点赞）
- `#/blog/new/{shopId}`：为某家店铺发布探店笔记
- `#/blog/{id}`：笔记详情、点赞、关注作者、评论/回复
- `#/user/{id}`：用户主页、粉丝/关注数、共同关注、TA 的笔记
- `#/follows/{id}`、`#/fans/{id}`：关注/粉丝列表
- `#/me`：个人中心、签到、关注/粉丝入口
- `#/me/edit`：编辑昵称、城市、介绍、性别、生日
- `#/orders`：我的订单（待支付可支付/取消，已支付可核销/申请退款）

对应后端接口：`/shop-comments/of/shop/{id}`、`/shop-comments`、
`/shop-comments/my-blogs/{shopId}`、`PUT /shop-comments/like/{id}`、
`/blog-comments/of/blog/{id}`、`/blog-comments`、
`/follow/follows/{id}`、`/follow/fans/{id}`、`PUT /user/info`、`PUT /user/profile`。
