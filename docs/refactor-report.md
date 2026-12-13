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
| 5 | — | 前端分页去重 | **跳过**（理由见第 5 节） |
| 6 | — | `VoucherOrderConsumer` 拆分 | **跳过**（前置条件未满足） |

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
`mvn test` 79 用例全绿，`mvn test -Pintegration` 6 用例全绿。

---

## 5. 阶段 5：前端分页去重（跳过）

**没有做，理由是硬性的**：

1. 验收要求「每改一处就人工回归一处」（首页滚动、店铺评论、笔记评论含楼中楼点赞、订单倒计时、空态、连点只发一次）；
2. 本环境没有浏览器自动化工具，我无法真正点击验证；`app.js` 又零构建、DOM 与 `request()` 直接耦合；
3. 任务总则写明「行为零变化是硬验收」，阶段 5 本身也标注「可独立跳过」。

在无法验证交互的前提下改 4 处分页，属于用「看起来对」换「可能坏」，与硬验收冲突，所以停在这里。

**要继续的话**，需要满足其一：

- 给我一个可跑的浏览器（Playwright / Selenium / 或允许我装 Playwright 的 chromium）；
- 或者你同意「我先改 1 处（店铺评论），你在浏览器点一遍确认，再改剩下 3 处」。

补充：`blogState` 只有 `{ tab: 'hot' }`，本来就没有游标分页，可抽的是 4 处而不是 5 处。

---

## 6. 阶段 6：`VoucherOrderConsumer`（跳过）

前置条件是「阶段 1–5 全部落地 + 秒杀测试稳定 3 次」。阶段 5 未做，条件不满足；
秒杀测试本身 3 轮全绿，可作为将来动它的安全网。

---

## 7. 遗留问题

| 问题 | 状态 |
|---|---|
| 图片历史（64.5 MB）未从 `.git` 重写 | 等你决定，两方案已给 |
| 145 组重复图（29.4 MB）仍在磁盘 | 按 A 方案只退出跟踪，未物理删除 |
| ryuk 被禁用 | 异常退出可能留下容器，需手动 `docker rm -f` |
| 前端分页重复代码 | 未处理（见第 5 节） |
| `PlanExecuteFlow.run` 63 行、`ShopVectorIndexer.lookup` 42 行 | 既有代码，任务禁止本阶段改动 |
| MCP 连接建立、embedding 真实召回 | 无自动化测试，靠手测 |

---

## 8. 复现

```powershell
cd C:\develop\Git\Reposity\xiangli\xiangli

mvn -q test                      # 79 用例，不启动 Docker
mvn test -Pintegration           # 6 个容器化集成用例
mvn -q -DskipTests package

# 生产端点自检（需 prod + token）
$env:XIANGLI_SYNC_TOKEN='0123456789abcdef'
mvn -q spring-boot:run "-Dspring-boot.run.arguments=--spring.profiles.active=prod --server.port=8084"
```
