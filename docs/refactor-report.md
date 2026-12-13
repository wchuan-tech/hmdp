# 还债重构报告（阶段 1–4）

> 最后核对：2026-12-13
> 分支：`feature/spring-boot-3`　基线：`eafad9f`

## 0. 总览

| 阶段 | 提交 | 内容 | 结果 |
|---|---|---|---|
| 1 | `fe8e776` | 配置外置 + 生产端点收敛 | 完成，prod 下敏感端点 404 |
| 2 | `4fcb3ff` | 图片退出 git 跟踪 + 重复图扫描 | 完成，314 个文件退出跟踪，磁盘未动 |
| 3 | `4490a81` | 6 个 Testcontainers 集成用例 | 完成，3 轮全绿 |
| 4 | `2a2b2c5` | 拆分 `AiServiceImpl` | 完成，748 → 59 行，行为字节级一致 |
| 5 | `fd9b61a` | 前端分页去重 + Playwright 回归 | 完成，行数 1665 → 1664，改造前后结果一致 |
| 6 | `cb16e11` | `VoucherOrderConsumer` 拆分 | 完成，405 → 65 行，4 轮全绿；补 3 个可靠性用例（`4b1c2f7`） |

每个阶段单独一个提交，可单独 `git revert`。

---

## 1. 配置外置 + 端点收敛（`fe8e776`）

改动 8 个文件（+187 / −12）：

- `application.yaml`：`upload-dir` 改为 `${XIANGLI_UPLOAD_DIR:默认值}`；高德 Key 文件路径改为 `${XIANGLI_AMAP_KEY_FILE:../xiangli-amap-key.yaml}`，代码与配置里不再写死 `C:/develop`；
- 新增 `UploadProperties`：上传目录只有一个读取入口，`UploadController` 与 `ShopImageDownloader` 不再各自 `@Value`；
- 新增 `ProdGuard`：prod profile 下 `XIANGLI_SYNC_TOKEN` 为空或短于 16 位 → 启动失败；
- `application-prod.yaml`：Actuator 只暴露 `health,info`，`show-details: never`、`show-components: never`；
- `MvcConfig` 放行 `/error`：修复「未暴露端点本来该 404，却被登录拦截器改写成 401」；
- 新增 `docs/ops-checklist.md`。

**证据**：

| 检查 | 结果 |
|---|---|
| 本地零配置上传 | 200，落盘默认目录，删除接口 200 |
| prod 无 token 启动 | 失败：`生产环境必须配置 XIANGLI_SYNC_TOKEN（至少 16 位）…` |
| prod `/actuator/health` / `info` | 200 / 200，body 只有 `{"status":"UP"}` |
| prod `env`/`beans`/`configprops`/`metrics`/`threaddump` | 全部 **404** |
| `git grep "C:/develop"` | 只剩 `application.yaml` 的默认值一处 |

---

## 2. 仓库瘦身（`4fcb3ff`）

- 新增 `tools/find-duplicate-images.ps1`（只打印）；
- 扫描结果：**302 张图 / 64.5 MB，145 组内容完全相同，可省 29.4 MB**；
- 按 A 方案执行：`git rm --cached` 让 314 个文件退出跟踪，**磁盘文件一个没动**，URL 全部可用；
- `.gitignore` 排除 `nginx-1.18.0/html/xiangli/imgs/`；
- `docs/ops-checklist.md` 补「图片目录」一节（部署挂载 + 本地恢复命令）。

**证据**：git 跟踪图片 314 → 0；磁盘 359 文件 / 80.7 MB 不变；nginx 随机抽 3 张图 200 且字节数正确。

**遗留**：历史里的 64.5 MB 没有重写。两条方案（保持历史 / `git filter-repo` 重写 + force push）已在会话里给出，等你决定，未执行。

---

## 3. 集成测试（`4490a81`）

- 引入 testcontainers（core / mysql / junit-jupiter），surefire 默认排除 `integration` tag；
- `AbstractIntegrationTest`：MySQL 8.4 + Redis 7，整 JVM 共享，`@DynamicPropertySource` 指向容器；
- 6 个用例：秒杀不超卖、一人一单、越权读订单（含正向对照）、缓存穿透、支付取消竞态（5 轮）。
  （阶段 6 之后又补了 3 个消费者可靠性用例，总数 9。）

| 运行 | 用例 | 结果 | 耗时 |
|---|---:|---|---:|
| `mvn test` | 79 | 全绿，**不启 Docker** | 约 28s |
| `mvn test -Pintegration` 第 1 轮 | 6 | 全绿 | 53.3s |
| 第 2 轮 | 6 | 全绿 | 46.2s |
| 第 3 轮 | 6 | 全绿 | 50.3s |

耗时大头是首个测试类的容器 + 上下文启动（约 25s）；**未观察到 flaky**。

**环境坑**：本机镜像站拉不到 `testcontainers/ryuk`，surefire 设了
`TESTCONTAINERS_RYUK_DISABLED=true`，由测试在 JVM 退出时 `stop()` 容器；
异常 kill 可能留下容器。

---

## 4. 拆分 `AiServiceImpl`（`2a2b2c5`）

| 指标 | 改造前 | 改造后 |
|---|---:|---:|
| `AiServiceImpl` 行数 | 748 | **59** |
| `chat` 方法行数 | 106 | **29** |
| 单文件最长方法 | 106 | 45（`PlanExecuteFlow.run` 63、`ShopVectorIndexer.lookup` 42 为既有代码，未动） |
| 行覆盖 | 31.6% | **34.1%** |
| 分支覆盖 | 23.6% | **27.7%** |

新结构：

```
service/impl/AiServiceImpl      薄门面，5 个委托方法
chat/AiChatOrchestrator         编排：prepare / assemble（chat 29 行）
chat/AiConversationSupport      历史清洗、记忆读取
chat/AiReplyAssembler           链接与 sources
retrieval/AiRetrievalService    关键词表、区域/品类抽取、语义补位
prompt/AiPromptFactory          prompt 文本、score10
draft/AiDraftService            草稿生成与解析
summary/AiSummaryService        摘要与缓存
json/JsonExtractor              合并 extractJson 与 PlanJson.extract（PlanJson 已删）
```

**行为等价证据**：无 Key 模式（`XIANGLI_AI_ENABLED=false`）抓 6 条固定输入
（寒暄 / 单店问答 / 推荐 / 规划 / draft / summary），改造前后响应**字节完全一致，差异 0**。

测试净增 12 个用例（新增 6 类 20 个，删除 2 个引用旧私有方法的测试）；
`mvn test` 79 用例全绿（当时含 5 个 `@Disabled`；T-08 删除后为 76），`mvn test -Pintegration` 6 用例全绿（之后补到 9 个）。

---

## 5. 前端分页去重（`fd9b61a`）

`app.js` 里 4 处同构分页（首页、店铺评价、笔记评论、我的订单）改为复用一套工具：

- 新增 `createPagedList`：游标 `lastId`、`hasMore`、追加/覆盖、按钮「加载中…」、连点保护；
- 新增 `moreButton`：按钮的创建/移除/显隐一处处理；
- `blogState` 只有 `{ tab: 'hot' }`，本来就没有游标分页，未动。

行数 **1665 → 1664（−1）**。这不是靠删代码换体积：4 个渲染函数仍是页面专属，
收益是重复的游标/追加/按钮逻辑集中到一处；任务书允许的上限是「增加不超过 30 行」，这里是略降。

**顺手修了一个隐藏 bug**：`orderState` 原本在 `renderOrders` 里整体重新赋值，
分页器会持有旧对象，改造后订单列表直接为空（E2E 第一次跑就暴露了）；已改为原地重置。

### 验证方式

`tools/e2e/pagination.js`：Playwright（playwright-core + 本机 Edge，不下载浏览器）
驱动真实页面，点位覆盖任务书要求的 5 项 + 连点。

| 场景 | 断言 | 改造前 | 改造后 |
|---|---|---|---|
| 首页分页 | 项数 / 页数 / 重复 | 155 / 30 / 0 | 155 / 30 / 0 |
| 店铺评价 | 项数 / id 唯一 / 按钮消失 | 30 / 30 / ✓ | 30 / 30 / ✓ |
| 笔记评论 | 项数 / 文本唯一 / 按钮消失 | 25 / 25 / ✓ | 25 / 25 / ✓ |
| 我的订单 | 项数 / 订单号唯一 | 19 / 19 | 19 / 19 |
| 空态 | 显示「这一带还没有店铺」且店铺数 0 | ✓ | ✓ |
| 连点「加载更多」 | 只发 1 次请求 | 1 | 1 |

改造前后 `result.json` **完全一致**；截图在 `tools/e2e/artifacts/{baseline,after}/`（未入库）。
测试数据由 `tools/e2e/seed.sql` 生成（店铺 10、笔记 100059 各 25 条一级评论），
文件顶部有清理语句。

复现：

```powershell
# 1) 写测试数据 + 登录 token（脚本会读 login:token:e2e-token）
mysql -uroot -proot xiangli < tools/e2e/seed.sql
# 2) 跑
cd tools/e2e; npm install; node pagination.js after
```

> 局限：脚本验证的是「数据与交互不重不漏」，视觉像素差异没做断言；
> 截图留了 5 张，需要人眼确认时可以看 `artifacts/after/`。

## 6. `VoucherOrderConsumer` 拆分（`cb16e11`）

405 行里混了「消费循环 + 重试 + DLQ + 幂等」四件事，拆成 6 个类：

| 类 | 行 | 职责 |
|---|---:|---|
| `VoucherOrderConsumer` | 65 | 生命周期：建组、按配置起 N 个 poller、优雅停机 |
| `StreamGroupManager` | 102 | 建组、BUSYGROUP / NOGROUP 识别、组状态收敛为单例 |
| `VoucherOrderStreamPoller` | 104 | 单消费者拉取循环：批量读、周期认领调度、退避、NOGROUP 重建 |
| `VoucherOrderMessageHandler` | 90 | 反序列化、按用户加锁、事务落库、ACK / 幂等 |
| `PendingMessageRecovery` | 131 | 回捞自己的 PEL、认领空闲超时消息、触发死信 |
| `DeadLetterQueue` | 81 | 死信写入：先写 DLQ，成功后 ACK + 删除原消息 |

**行为保持**：ACK 三条路径（成功 ACK / `DuplicateKeyException` 也 ACK / 其他异常不 ACK）、
DLQ「先写后删」顺序、Redisson 看门狗锁语义、消费者命名（主机名-序号）、日志前缀都没有改。

**验证**：

- `mvn test`：76 用例全绿（当时 79，含 5 个 `@Disabled`）；
- `mvn test -Pintegration`：连续 **4 轮**全绿（当时每轮 6 个用例，补测试后为 9 个；含 200 线程抢 100 库存）；
- 启动耗时单类对比：拆前 55.1s / 拆后 42.7s。本轮全量跑出 ~81s、早前 ~50s，
  是容器启动与关闭的环境波动（Hikari 在退出阶段报连接已关闭），不是拆分引入——
  单类对比反而是拆后更快。

**补充测试（`4b1c2f7`）**：三个针对性用例已补，走真实容器：

| 用例 | 做法 | 断言 |
|---|---|---|
| 重复投递幂等 | 同内容消息投两次 | 只落一单，PEL 清空 |
| 失败重试 | 先占住用户锁，再发消息，随后放锁 | 消息留在 PEL，锁释放后认领重试成功 |
| 超限转死信 | 持续占锁，`max-delivery=2` | 进 DLQ、原消息删除、PEL 清空、不落库 |

用 `@TestPropertySource` 把认领间隔压到 200ms，没有往业务代码加测试开关。
`mvn test -Pintegration` 9 个用例连续 2 轮全绿（61.9s / 87.9s）。

剩余未覆盖：**崩溃恢复**（`recoverOwnPending` 只在启动时走一次，需要重启进程才能验证）。

## 7. 遗留问题

| 问题 | 状态 |
|---|---|
| 图片历史（约 34.6 MB git 对象） | 决策：不重写（单人维护）；理由与将来重写条件见 `docs/ops-checklist.md` §4.1 |
| 145 组重复图（29.4 MB）仍在磁盘 | 按 A 方案只退出跟踪，未物理删除 |
| ryuk 被禁用 | 异常退出可能留下容器，需手动 `docker rm -f` |
| 前端分页 | 已去重（见第 5 节）；视觉回归未做像素断言 |
| `PlanExecuteFlow.run` 63 行、`ShopVectorIndexer.lookup` 42 行 | 既有代码，任务禁止本阶段改动 |
| MCP 连接建立、embedding 真实召回 | 无自动化测试，靠手测 |
| 消费者崩溃恢复（`recoverOwnPending`） | 重试 / 死信已补用例；启动回捞仍需重启进程验证 |
| E2E 测试数据（PAGETEST 评论） | 只用于本地回归；清理语句在 tools/e2e/seed.sql 顶部 |

---

## 8. 复现

```powershell
cd C:\develop\Git\Reposity\xiangli\xiangli

mvn -q test                      # 76 用例，不启动 Docker
mvn test -Pintegration           # 9 个容器化集成用例
mvn -q -DskipTests package

# 前端分页回归（需本机 Edge）
cd tools/e2e; npm install; node pagination.js after

# 生产端点自检（需 prod + token）
$env:XIANGLI_SYNC_TOKEN='0123456789abcdef'
mvn -q spring-boot:run "-Dspring-boot.run.arguments=--spring.profiles.active=prod --server.port=8084"
```
