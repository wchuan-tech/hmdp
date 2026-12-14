# 测试报告：单元 / 集成 / 回归

> 最后核对：2026-12-13

> 记录时间：2026-12-13
> 环境：Windows 11 / JDK 21.0.11 / Spring Boot 3.5.16 / Maven（系统安装）/ MySQL 8.4 / Redis 7.4.9
> 代码基线：`57adf54`（Agent 循环交给框架 tool calling）+ 本文件的 10 个路由用例

---

## 1. 测试分层

| 层次 | 定义 | 依赖 | 数量 |
|---|---|---|---|
| 单元测试 | 只测一个类，外部依赖全部 mock 或内存实现 | 无（不启 Spring） | 57 |
| 集成测试 | `@SpringBootTest`，真实 MySQL（`xiangli_test`）+ 真实 Redis | MySQL + Redis | 11 |
| 冒烟测试 | 启动完整 Web 上下文，打一次 `/ai/chat`，确认无 Key 时降级 | MySQL + Redis | 1（含在集成 11 里） |
| 容器集成 | Testcontainers 起 MySQL + Redis，`@Tag("integration")` | Docker | 9（`mvn test -Pintegration`） |
| 回归测试 | 连续多轮跑全量，确认结果与耗时稳定 | 同上 | 3 轮 |

「回归」在本项目里不是单独一套用例，而是**把全量重复执行、比对失败数与耗时**：
AI 链路改动频繁，一次绿灯不代表稳定，所以记录连续 3 轮的数据。

---

## 2. 测试清单

### 2.1 单元测试（57）

| 测试类 | 用例 | 耗时* | 覆盖什么 |
|---|---:|---:|---|
| `AgentLoopFlowTest` | 9 | 3.506s | 编排层：直接回答、工具轨迹、空回答回落、调用失败上抛、并发隔离、超限/超时兜底（T-01）、工具计数 |
| `TracedToolCallingManagerTest` | 6 | 0.065s | 框架钩子：轨迹记录、超限终止指令、二次超限抛 `TOOL_LIMIT`、工具异常转文本、无 trace 透传、超时 |
| `AiToolRegistryTest` | 5 | 1.044s | 本地 + MCP 工具合并、重名加 `mcp_` 前缀、总数上限 20、MCP 异常转文本 |
| `AiChatMemoryTest` | 5 | 0.009s | 窗口截断、LRU 淘汰、内容清洗、清空、空 id |
| `AmapShopMapperTest` | 4 | 0.035s | 高德 POI → 实体字段映射 |
| `ShopVectorIndexerTest` | 4 | 0.581s | 索引构建、语义排序、增量删除、embedding 异常降级 |
| `AiChatOrchestratorTest` | 5 | 0.050s | L4 单路径：空消息/无 Key/工具计数反推 route/mode=plan 弃用；记忆写入时机 |
| `AiConversationSupportTest` | 4 | 0.040s | 历史清洗：截断、10 条上限、角色归一、合并去重 |
| `AiRetrievalServiceTest` | 5 | 0.052s | 语义补位：命中≥3 不走向量、去重合并、封顶 5、看单店不补位 |
| `AiReplyAssemblerTest` | 2 | 0.010s | sources 去重保序、links 按 id 去重 |
| `AiPromptFactoryTest` | 2 | 0.010s | `score10` 边界、单店上下文 |
| `AiDraftServiceTest` | 3 | 0.020s | JSON 前后带解释、标题截断、非 JSON 容错 |
| `AmapPlaceParserTest` | 3 | 0.659s | 高德地址/商圈文本解析 |

\* 耗时为含 JaCoCo agent 的单轮测量，不含 JVM 启动。

### 2.2 集成与冒烟（11）

| 测试类 | 用例 | 耗时 | 覆盖什么 |
|---|---:|---:|---|
| `OrderStateMachineTest` | 10 | 6.361s | 订单 6 状态迁移、余额扣减、库存回补、退款幂等、8 线程并发支付幂等 |
| `AiChatFallbackSmokeTest` | 1 | 9.816s | 完整 Web 上下文启动 + 无 Key 时 `/ai/chat` 返回 `fallback=true` |

> `XiangliApplicationTests`（5 个手工造数方法，原 `@Disabled`）已删除（T-08）：
> 造数能力保留在 `tools/e2e/seed.sql` 与 `docs/data-scale-up.md`，不再保留被跳过的测试。

集成测试跑在独立库 `xiangli_test`（Flyway 建表）+ 本机 Redis，
数据用固定 id `990001`，每个用例前后清理。

---

## 3. 执行结果

### 3.1 全量（回归 3 轮）

```
mvn -q test
```

| 轮次 | 退出码 | 用例 | 失败 | 错误 | 跳过 | 耗时 |
|---|---|---:|---:|---:|---:|---:|
| 1 | 0 | 67 | 0 | 0 | 5 | 25.2s |
| 2 | 0 | 67 | 0 | 0 | 5 | 24.7s |
| 3 | 0 | 67 | 0 | 0 | 5 | 25.0s |

- 67 个用例 = 62 执行 + 5 跳过（当时含 `@Disabled` 的手工造数工具）
- 三轮耗时波动 **±0.5s（约 2%）**，无偶发失败

> 上表是阶段 3 的口径。T-01/T-08 之后为 76 用例；**L4 删除 10 个路由用例、补 2 个后为 68 用例、0 跳过**（含 11 个本地集成）。

### 3.2 分层执行

| 范围 | 命令 | 用例 | 耗时 |
|---|---|---:|---:|
| 只跑单元 | `mvn -q "-Dtest=!OrderStateMachineTest,!AiChatFallbackSmokeTest" test` | 57 | 11.6s |
| 只跑集成 | `mvn -q "-Dtest=OrderStateMachineTest,AiChatFallbackSmokeTest" test` | 11 | 24.1s |
| 打包 | `mvn -q -DskipTests package` | — | 产出 69.9 MB jar |

> 上面两行是引入 Testcontainers **之前**的测量；容器化集成测试见第 8 节，两者不冲突但别混着引用。

集成测试单独跑几乎和全量一样慢——时间都花在启动 Spring 上下文与建连上，不在断言上。

### 3.3 覆盖率（JaCoCo 0.8.12，临时执行，未改动 pom）

```
mvn -q org.jacoco:jacoco-maven-plugin:0.8.12:prepare-agent test \
      org.jacoco:jacoco-maven-plugin:0.8.12:report
```

| 指标 | 覆盖 | 说明 |
|---|---:|---|
| 行覆盖 | **34.1%**（1060 / 3104） | 全项目，阶段 4 拆分后重测 |
| 分支覆盖 | **27.7%**（386 / 1393） | 全项目，阶段 4 拆分后重测 |
| 指令覆盖 | — | 本轮未单独测量 |

AI 模块按包拆分（下表是阶段 4 拆分**前**的测量，类被拆开后百分比不再可比）：

| 包 | 行覆盖 | 说明 |
|---|---:|---|
| `ai.router` | **97.7%** | 纯规则，新增用例后接近全覆盖 |
| `ai.memory` | **90.5%** | LRU / 窗口 / 清洗都有用例 |
| `ai.embedding` | 66.8% | 索引与检索主路径覆盖；真实 HTTP 调用未覆盖 |
| `ai.dto` | 55.6% | record 的 getter 为主 |
| `ai.agent` | 48.4% | 编排与钩子覆盖好；`AgentTrace`、`AiToolBox` 部分分支未覆盖 |
| `ai`（根：AiClient/AiProperties/AiHealthIndicator） | 26.5% | `AiClient` 需要真实 HTTP，单测只到 mock 边界 |
| `ai.mcp` | 25.4% | 只覆盖了适配器的改名/异常与合并；连接建立未覆盖（需要外部进程） |
| `ai.controller` | 14.3% | 只有冒烟测试打了一个接口 |
| `ai.service.impl` | 14.9% | `AiServiceImpl` 328 行，只有 `mergeSemantic` / `remember` 两个辅助方法被直接测到 |

---

## 4. 覆盖缺口与原因（不粉饰）

| 缺口 | 原因 | 是否值得补 |
|---|---|---|
| `AiServiceImpl.chat()` 主流程（检索 + 路由分发） | 依赖 10+ 个协作者，构造成本高；行为已由各子流程的用例间接覆盖 | 可补，但收益低于维护成本 |
| `AiClient` 真实 HTTP | 需要外部模型服务，单测只能到异常包装边界 | 不适合自动化，靠手测 |
| `McpToolProvider` 连接建立 | 需要真实子进程；已用 demo server 手测 | 手测覆盖 |
| Controller 层 | 只有冒烟测试打了一个接口 | 可补 `@WebMvcTest`，优先级低 |
| 全部工具类（`RegexUtils`、`PasswordEncoder` 等） | 非本次改动范围 | 后续按需 |

**结论**：覆盖率数字不高，但**改动集中的 AI 链路覆盖是有的**——router 97.7%、memory 90.5%，
agent 编排 + 钩子有 16 个用例。全项目 34.1% 主要被大量未测试的 CRUD/配置类拉低。

---

## 5. 环境前置（踩过的坑）

集成测试需要 **MySQL 3306 和 Redis 6379 都在运行**。

本次第一次执行全量时 Redis 未启动，结果：

```
用例=67 失败=0 错误=11 跳过=5
java.lang.IllegalStateException: Failed to load ApplicationContext
```

11 个错误全部来自两个 `@SpringBootTest`（`OrderStateMachineTest` + `AiChatFallbackSmokeTest`）。
启动 Redis 后立即恢复全绿。**不是代码问题，是环境前置没满足。**

启动方式：

```powershell
# Redis（本机 Windows 版）
Start-Process C:\develop\Redis\redis-server.exe C:\develop\Redis\redis.conf -WorkingDirectory C:\develop\Redis

# MySQL 需已在 3306 监听；测试库 xiangli_test 由 Flyway 自动建
```

---

## 6. 复现命令

```powershell
cd C:\develop\Git\Reposity\xiangli\xiangli

# 全量（含集成，需 MySQL + Redis）
mvn -q test

# 只跑单元（无外部依赖）
mvn -q "-Dtest=!OrderStateMachineTest,!AiChatFallbackSmokeTest" test

# 只跑集成
mvn -q "-Dtest=OrderStateMachineTest,AiChatFallbackSmokeTest" test

# 覆盖率（不改 pom）
mvn -q org.jacoco:jacoco-maven-plugin:0.8.12:prepare-agent test `
      org.jacoco:jacoco-maven-plugin:0.8.12:report
# 报告：target/site/jacoco/index.html
```

---

## 7. 变更记录

| 日期 | 用例总数 | 执行 | 失败 | 行覆盖 | 备注 |
|---|---:|---:|---:|---:|---|
| 2026-12-13 | 85 | 76（默认）+ 9（容器集成） | 0 | 34.1% / 27.7% | 新增路由/纯函数/消费者共 33 个用例；T-01 补 2 个超限兜底；T-08 删除 5 个 `@Disabled` 手工工具（-5 跳过） |
| 2026-12-14 | 77 | 68（默认）+ 9（容器集成） | 0 | —（未重测） | L4 删除意图路由：删除 10 个路由用例，补 1 个工具计数用例、1 个单路径用例（68 + 9 = 77） |
| 2026-12-12 | 57 | 52 | 0 | 31.2% | Agent 循环改造后的基线 |

> 用例总数包含 `@Disabled` 的 5 个手工工具方法，所以「执行数」比总数少 5。
---

## 8. 集成测试（Testcontainers）

阶段 3 新增，目的是给后续重构建安全网，不是堆覆盖率。

### 8.1 运行方式

```powershell
mvn test              # 默认：只跑单元与本地集成，不启动 Docker
mvn test -Pintegration # 只跑 @Tag("integration")，需要 Docker
```

实现方式：

- `pom.xml` 的 surefire 默认 `<excludedGroups>integration</excludedGroups>`；
- `-Pintegration` profile 把 `<groups>` 设为 `integration`、排除项设为 `none`；
- 容器在 `AbstractIntegrationTest` 静态块里启动一次（MySQL 8.4 + Redis 7），全 JVM 共享；
- 数据源与 Redis 地址用 `@DynamicPropertySource` 指向容器，不碰本机库。

> **本机限制**：镜像站拉不到 `testcontainers/ryuk`，因此 surefire 里设了
> `TESTCONTAINERS_RYUK_DISABLED=true`，并由测试在 JVM 退出时自己 `stop()` 容器。
> 代价是异常退出（kill -9）可能留下容器，需要手动 `docker rm -f`。

### 8.2 场景与实测耗时（6 个用例 = 5 个场景 + 1 个正向对照）

| # | 测试 | 断言 | 耗时（3 轮） |
|---|---|---|---|
| 1 | 秒杀并发不超卖 | 库存 100、200 用户并发：成功 100、订单 100、Redis/DB 库存均为 0 | 5.31 / 5.19 / 5.15s |
| 2 | 一人一单 | 同一用户 10 并发：成功 1、订单 1 | 同上（同一次上下文） |
| 3 | 越权读订单 | 用户 A 读用户 B 订单：`success=false` 且文案「订单不存在」；本人可读（正向对照） | 2.25 / 2.28 / 3.36s |
| 4 | 缓存穿透 | 不存在的 shopId 查两次：DB 只查 1 次、空值缓存为 `""`、TTL > 0 | 28.95 / 32.49 / 32.08s（含上下文启动） |
| 5 | 支付与取消竞态 | 5 轮并发：只出现一个终态；余额与库存各只动一次；Redis 与 DB 库存一致 | 0.82 / 0.93 / 0.96s |

总耗时：53.3s / 46.2s / 50.3s（三轮，均为 6 个用例时测）。

### 8.3 稳定性与 flaky 判断

- 三个轮次 6 个用例全部通过（当时 6 个；补消费者用例后为 9 个），**未观察到 flaky**。
- 耗时大头是 `CachePenetrationIntegrationTest`（首个类，承担 Spring 上下文与容器启动约 25s），
  不是用例本身慢。
- 秒杀测试用轮询等待消费者落库（最长 60s），不是固定 `sleep`；竞态测试跑 5 轮以覆盖两种胜者。

### 8.4 与既有测试的关系

`OrderStateMachineTest` 仍跑在本机 MySQL/Redis（未迁移到容器），
它和新增的 5 个场景是互补的：状态机测单条订单的迁移，这里测并发与安全边界。
---


### 8.5 消费者可靠性（阶段 6 补）

`VoucherOrderConsumerIntegrationTest`（3 个用例，`@Tag("integration")`），
用 `@TestPropertySource` 把 `claim-min-idle-ms` / `claim-interval-ms` 压到 200ms、
`max-delivery` 设为 2、锁等待设为 0——靠「占住下单锁」制造稳定失败，没有往业务代码加测试开关。

| 用例 | 做法 | 断言 |
|---|---|---|
| 重复投递幂等 | 同内容消息投两次 | 只落一单，PEL 清空 |
| 失败重试 | 先占锁，再发消息；随后放锁 | 消息留 PEL，认领重试后落库、PEL 清空 |
| 超限转死信 | 持续占锁 | 进 DLQ，原消息删除，PEL 清空，不落库 |

此时集成用例总数为 **9**（原 6 + 消费者 3），连续 2 轮全绿：61.9s / 87.9s。

未覆盖：`recoverOwnPending`（启动时回捞自己的 PEL）需要重启进程才能验证，仍无自动化。

## 9. 阶段 4 拆分后的测试补充

`AiServiceImpl` 从 748 行拆成 8 个类后，新增 6 个纯函数测试类（20 个用例），
同时删掉了两个引用旧私有方法的测试（`AiServiceImplMemoryTest` / `AiServiceImplSemanticTest`），
用例净增 12 个：

| 测试类 | 用例 | 覆盖 |
|---|---:|---|
| `AiConversationSupportTest` | 4 | 截断、10 条上限、角色归一、最新用户发言、记忆合并去重 |
| `AiChatOrchestratorTest` | 4 | 记忆写入时机（成功写、降级不写、未开启不写、空问题不写） |
| `AiRetrievalServiceTest` | 5 | `firstHit` 忽略大小写、语义补位三条边界 |
| `AiReplyAssemblerTest` | 2 | sources 去重保序、links 按 id 去重 |
| `AiPromptFactoryTest` | 2 | `score10` 边界、单店上下文 |
| `AiDraftServiceTest` | 3 | JSON 前后带解释、标题截断、非 JSON 容错 |

行为等价的证据是**结构 diff**：无 Key 模式下 6 条固定输入，改造前后响应字节完全一致
（见 `temp/baseline` 与 `temp/after2`，均为临时目录，不入库）。
---

## 10. 前端分页回归（Playwright）

阶段 5 的验证手段，脚本在 `tools/e2e/pagination.js`，用 playwright-core 驱动本机 Edge（不下载浏览器）。

| 场景 | 断言 | 结果 |
|---|---|---|
| 首页分页 | 155 项 / 30 页 / 重复 0 | 通过 |
| 店铺评价 | 30 项，id 唯一，按钮消失 | 通过 |
| 笔记评论 | 25 项，文本唯一，按钮消失 | 通过 |
| 我的订单 | 19 项，订单号唯一 | 通过 |
| 空态 | 「这一带还没有店铺」，店铺数 0 | 通过 |
| 连点加载更多 | 只发 1 次请求 | 通过 |

改造前后 `result.json` 完全一致。测试数据由 `tools/e2e/seed.sql` 生成
（店铺 10、笔记 100059 各 25 条一级评论，`status=0`），清理语句在同文件顶部。

```powershell
mysql -uroot -proot xiangli < tools/e2e/seed.sql
cd tools/e2e; npm install; node pagination.js after
```
---

## 11. 运行时验证（T-03）

验证「工具循环确实由框架 + TracedToolCallingManager 驱动」，而不是只有单测的 mock：

| 检查 | 证据 |
|---|---|
| 启动日志 | `c.x.m.ai.agent.AiToolCallingConfig : 工具循环由框架驱动：已注册 TracedToolCallingManager` |
| 真实 Agent 请求 | `mode=agent` 问「店铺 2 详情」：`steps` 含 `第 1 次工具调用：shopDetail({"shopId": 2}) → 麦当劳(桂林西城南路餐厅)｜…`，`links` 含该店 |
| 全量构建 | `mvn -B -q clean package`：exit 0，50.3s，产物 `xiangli-0.0.1-SNAPSHOT.jar` 69.9 MB |

> 该请求走真实 DeepSeek Key（`tools/run-with-ai-key.ps1`），不是无 Key 的演示分支。