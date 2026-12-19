# 生产部署检查清单

> 最后核对：2026-12-13
> 适用版本：`eafad9f` 之后的代码

生产启动命令：

```bash
SPRING_PROFILES_ACTIVE=prod java -jar xiangli-0.0.1-SNAPSHOT.jar
```

`prod` profile 会做两件事：日志收敛到 info、Actuator 只暴露 `health`/`info`；
并在启动时校验 `XIANGLI_SYNC_TOKEN`（不配或过短直接启动失败）。

---

## 1. 必配环境变量

| 变量 | 默认值 | 不配会发生什么 |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | 无 | 不设为 `prod` 时：日志是 debug（写量大）、Actuator 暴露 5 个端点、sync-token 校验不生效 |
| `XIANGLI_SYNC_TOKEN` | 空 | **prod 下启动直接失败**（校验长度 ≥ 16）。若绕过 profile，`POST /shop/sync` 处于免登录白名单且「空 token = 不校验」，任何人都能触发高德全量同步、烧配额、覆盖店铺数据 |
| `XIANGLI_UPLOAD_DIR` | 本机绝对路径（`C:/develop/.../imgs/`） | 用默认值时会往一个生产上不存在的目录写，上传接口报错；且 nginx 静态目录访问不到 |
| `XIANGLI_AMAP_KEY` | 空 | 高德同步接口返回「未配置 Key」，`/shop/sync` 不可用；AI 能力不受影响 |
| `DEEPSEEK_API_KEY` | 空 | AI 全部降级为 `fallback=true` 的演示文案（页面不白屏，但没有真实回答） |
| `XIANGLI_AI_MODEL`（可选） | `deepseek-chat` | 同时作用于 `xiangli.ai.model` 与 Spring AI 请求模型；文档当前推荐 `deepseek-flash` / `deepseek-v4-pro`（legacy 名已标退役，实测仍路由到 flash），切换前先核对 `docs/ai-deepseek.md` 的能力矩阵 |
| `XIANGLI_AI_JSON_OBJECT_MODE`（可选） | `false` | 开启后结构化调用发送 `response_format=json_object`；要求当前能力 `supportsJsonOutput=true` 且 prompt 含 json，DeepSeek 不支持 JSON Schema |
| `XIANGLI_AI_DISABLE_THINKING_WITH_TOOLS`（可选） | `true` | 思考模式模型（如 `deepseek-flash`）走工具时通过 `extraBody` 关闭思考；当前 Spring AI 1.1.8 不回传 `reasoning_content`，关闭它可能触发 400 |
| `XIANGLI_AI_DISABLE_THINKING_FOR_STRUCTURED`（可选） | `true` | 护栏/重写/草稿/摘要等结构化调用在思考模型上也关闭思考，避免 2s 护栏预算被思考延迟拖超时；非工具普通对话仍可思考 |
| `XIANGLI_AI_ACTIONS_SAMPLE_ENABLED`（可选） | `false` | 开启后注册演示写工具 `favoriteShop`（需用户确认、只写 Redis 演示数据）；生产保持关闭 |
| `XIANGLI_AI_ACTIONS_PENDING_TTL_SECONDS`（可选） | `300` | 待确认动作有效期；过期后未确认需重新发起 |
| `XIANGLI_AI_ACTIONS_CLAIM_LEASE_SECONDS`（可选） | `60` | 确认后“执行中”租约；租约过期但未写回终态时返回“状态未知”，不自动重领 |
| `XIANGLI_AI_ACTIONS_DONE_TTL_SECONDS`（可选） | `86400` | executed/failed/cancelled 终态标记保留时间；独立于 pending TTL，过期后再次 confirm 才退化为“不存在或已过期” |
| `XIANGLI_AI_READ_TIMEOUT_MILLIS`（可选） | `20000` | ChatClient 实际读超时（由 `AiHttpClientConfig` 绑定）；与 `spring.ai.retry.max-attempts=1` 一起保证 `1×(20s+0)+connect 5s ≤ 25s` Agent 预算 |
| `SPRING_DATASOURCE_URL` | `jdbc:mysql://127.0.0.1:3306/xiangli?...` | 连不上数据库，启动失败（Flyway 迁移也会失败） |
| `SPRING_DATASOURCE_USERNAME` / `PASSWORD` | `root` / `root` | 生产用 root 且弱口令，等于把库交出去 |
| `SPRING_DATA_REDIS_HOST` / `PORT` | `127.0.0.1` / `6379` | 连不上 Redis：启动失败（Redisson、Stream 消费者、缓存都依赖它） |
| `EMBEDDING_API_KEY`（可选） | 空 | 向量检索不启用（语义补位失效，关键词检索照常） |
| `XIANGLI_REINDEX_TOKEN`（可选） | 空 | `/ai/admin/reindex` 不做 token 校验；只要该接口不对外暴露即可接受 |

> 默认值仅用于本地开发。生产**每一个**都应该显式设置。

---

## 2. 启动后自检

```bash
# 1) 健康检查：应为 200，且 body 只有 status（show-details=never）
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8082/actuator/health
curl -s http://127.0.0.1:8082/actuator/health

# 2) 敏感端点必须 404
for ep in env beans configprops; do
  code=$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:8082/actuator/$ep)
  echo "/actuator/$ep -> $code"
done

# 3) 同步接口必须带 token（未带应被拒）
curl -s -o /dev/null -w '%{http_code}\n' -X POST http://127.0.0.1:8082/shop/sync

# 4) 上传目录可写（上传一张图，再用 nginx 地址访问）
curl -s -H "authorization: $TOKEN" -F "file=@test.png" http://127.0.0.1:8082/upload/blog
```

期望结果：

| 检查 | 期望 |
|---|---|
| `/actuator/health` | 200，`{"status":"UP"}`（无组件详情） |
| `/actuator/env` / `beans` / `configprops` | 404 |
| `POST /shop/sync` 不带 token | 非 200（被拒） |
| `POST /upload/blog` | 需登录。返回 `/blogs/u{userId}/{uuid}.png` 或 `.jpg`，访问时加 `/imgs` 前缀 |
| `POST /upload/blog/delete` | 需登录，表单参数 `name` 为上传时返回的原始路径。只允许删除本人新上传的文件 |

旧版图片没有可靠的上传人记录，继续提供静态访问，禁止通过删除接口操作。
仅接收 JPEG 和 PNG，单图最多 5 MiB，请求最多 6 MiB，宽高分别不得超过 8192，总计最多 1200 万像素。
上传盘默认预留 512 MiB，可用 `XIANGLI_UPLOAD_RESERVE_BYTES` 调整。此检查不能替代磁盘配额和容量监控。

### 依赖超时和订单积压

- Lettuce 建连 1 秒、命令 2 秒、池等待 500 毫秒。调整 `poll-block-seconds` 时，命令超时必须更长。
  会话读取失败后 2 秒内按匿名用户处理公开接口，受保护接口返回 503。公开接口自身依赖 Redis 时仍可能失败。
- Hikari 每实例最多 16 个连接，`XIANGLI_DB_POOL_SIZE` 可覆盖。获取连接最多 2 秒。结合数据库连接预算、实例数、
  连接等待时间和慢查询调整。获取连接的超时不限制 SQL 执行时间。
- 单消费组 g1 成功落库或成功转入死信后，`ack-order.lua` 原子确认并删除对应消息。
  多消费组只确认，不自动删除。未投递及待重试消息不按长度裁剪。
  `XLEN stream.orders` 到达 `XIANGLI_ORDER_BACKLOG`（默认 50000）时停止新预扣。
  监控 `XINFO GROUPS stream.orders` 的 lag、pending 和死信长度。旧版本已确认的历史消息仍占长度，
  上线前检查历史积压。禁止在有未处理订单时直接清空或按固定长度截断主流。
- Redis 推荐 AOF 每秒刷盘并保留 RDB，设置 `maxmemory-policy noeviction`，监控可用内存和磁盘。
  用 `INFO persistence` 确认 `aof_enabled:1` 和 `aof_last_write_status:ok`。
  每秒刷盘有约一秒写入损失窗口。单机部署没有自动故障转移，恢复后应核对订单、库存和待消费消息。

---

### 对话历史预算

以下参数都在 `xiangli.ai.context` 下。调整时用 `floor((max-prompt-tokens - reserve-completion-tokens) × (100 - safety-margin-percent) / 100)` 核算可用空间。
预留不可大于总预算。若必留消息已经超限，服务会告警并完整发送。

| 配置项 | 默认值 | 调大或启用的代价 |
|---|---:|---|
| `max-prompt-tokens` | 8000 | 可带更多历史，输入费用、首字节延迟和无关信息增加 |
| `reserve-completion-tokens` | 1024 | 给输出留更多空间，更早压缩历史。该值不直接限制模型生成长度 |
| `safety-margin-percent` | 15 | 容忍更大估算误差，可用原文空间减少 |
| `recent-turns` | 4 | 强制保留更多轮次，长回答可能使必留部分超预算 |
| `max-message-chars` | 2000 | 历史单条更长，占用更多内存和 token，当前问题不受此上限截断 |
| `summary-enabled` | true | 开启服务端记忆并提供会话 ID 后可用，压缩请求增加一次模型调用的费用与等待 |
| `summary-timeout-millis` | 3000 | 允许慢摘要完成，增加请求延迟和舱壁占用时间 |
| `max-summary-chars` | 800 | 更多细节，也占用更多系统消息空间，可能保留无关偏好 |
| `max-history-messages` | 60 | 放大请求体、反序列化开销与滥用风险，仅用于入口校验 |

`xiangli.ai.memory.enabled` 默认关闭。开启后 `max-messages` 默认 40，限定每个会话的原文来源，奇数向下取偶数（最少 2）。
`max-conversations` 默认 1000。两者调大会增加常驻内存，后者还会延长冷会话保留时间。
排查遗忘时先确认会话 ID 是否稳定，再检查 `steps` 和摘要超时日志。小预算示例见[上下文管理实测](ai-features.md)。

## 3. 监控指标

- Compose 启动时，Prometheus 在容器网络内抓取应用独立管理端口 `8083` 的 `/actuator/prometheus`。
- 本机 Prometheus 页面默认位于 `http://127.0.0.1:9090`，可用 `PROMETHEUS_PORT` 改端口；不要将管理端口或 Prometheus UI 绑定到公网地址。
- `xiangli.ai.model.duration` 和 `xiangli.ai.model.requests` 按 `operation`、`outcome` 记录模型调用耗时与结果；`xiangli.ai.inflight`、`xiangli.ai.rejected` 记录舱壁负载和拒绝次数。
- `xiangli.ai.tokens` 按 `type=prompt|completion|prompt_cache_hit|prompt_cache_miss|reasoning`、`model` 记录 token 用量（DeepSeek 缓存字段取不到时不计，不填 0 假数据）。
- 裸机 `prod` 部署默认将管理端口绑定到 `127.0.0.1:8083`。若需远程抓取，请通过内网监听地址、访问控制与防火墙显式配置 `MANAGEMENT_SERVER_ADDRESS`。

## 4. 配置外置说明

| 配置 | 位置 | 覆盖方式 |
|---|---|---|
| 上传目录 | `xiangli.upload-dir` | `XIANGLI_UPLOAD_DIR` |
| 高德 Key 文件 | `spring.config.import` | `XIANGLI_AMAP_KEY_FILE` |
| 高德 Key 本体 | `xiangli.amap.key` | `XIANGLI_AMAP_KEY` |
| 同步 token | `xiangli.amap.sync-token` | `XIANGLI_SYNC_TOKEN` |
| AI Key | `xiangli.ai.api-key` | `DEEPSEEK_API_KEY` |
| AI 模型 | `xiangli.ai.model` / `spring.ai.openai.chat.options.model` | `XIANGLI_AI_MODEL` |
| 模型能力矩阵 | `xiangli.ai.capabilities.*`（presets/全局覆盖） | 环境变量或 yaml 覆盖；详见 [ai-deepseek.md](ai-deepseek.md) |
| 人工确认演示工具 | `xiangli.ai.actions.sample-enabled` | `XIANGLI_AI_ACTIONS_SAMPLE_ENABLED`；默认关闭 |
| HITL 状态 TTL | `xiangli.ai.actions.pending-ttl-seconds / claim-lease-seconds / done-ttl-seconds` | 对应 `XIANGLI_AI_ACTIONS_*` 环境变量；默认 300/60/86400 |
| AI HTTP 超时 | `xiangli.ai.connect-timeout-millis / read-timeout-millis` | `XIANGLI_AI_CONNECT_TIMEOUT_MILLIS` / `XIANGLI_AI_READ_TIMEOUT_MILLIS` |
| Spring AI 重试 | `spring.ai.retry.max-attempts / backoff.*` | 默认 `max-attempts=1`，失败直接降级；如调大必须重新算预算（见 ai-deepseek.md §4.1） |
| MCP 可信只读名单 | `xiangli.ai.mcp.trusted-readonly-tools` | 默认空（fail-closed）；只列确认无写副作用的原始工具名 |
| 向量检索 | `xiangli.ai.embedding.*` | `EMBEDDING_BASE_URL` / `EMBEDDING_API_KEY` |

### 4.1 AI 能力与人工确认运维要点

- DeepSeek 当前模型名为 `deepseek-flash` / `deepseek-v4-pro`；`deepseek-chat` / `deepseek-reasoner` 文档标退役但实测仍路由到 flash。模型能力、缓存字段、错误码与降级规则见 [ai-deepseek.md](ai-deepseek.md)（每行标核对日期）。
- 能力不匹配（例如 `deepseek-reasoner` 走 Agent 工具）会抛 `CAPABILITY_TOOLS_UNSUPPORTED` 并走既有降级文案，不会 500；观察 `steps` 中的 code。
- **重试/超时**：`spring.ai.retry.max-attempts=1`（失败不重试）覆盖 chat/structured/tools；读超时 20s/建连 5s 由 `AiHttpClientConfig` 生效，最坏 `1×(20s+0)+5s ≤ 25s`。代价是单次 408/429/5xx 直接降级、没有自动重试；调大 `max-attempts` 前必须重新核对预算。
- **MCP**：默认关闭；启用后 MCP 工具默认 `readOnly=false, requiresConfirmation=true`，必须用户确认才执行；只有 `trusted-readonly-tools` 命中的原始工具名按只读直接执行。trusted 名单等于信任声明，启用前逐个核对，不要整体信任未知外部 server。
- 人工确认接口：`GET /ai/actions/{id}`（查看原样工具名/参数与状态）、`POST /ai/actions/{id}/confirm`、`POST /ai/actions/{id}/cancel`，均要求登录且仅发起人可操作。Redis 键：`xiangli:ai:action:{id}`（pending，默认 300s）、`...:claim:{id}`（执行中租约 60s）、`...:started:{id}`（状态未知识别，86400s）、`...:done:{id}`（executed/failed/cancelled，独立 86400s）；审计日志关键字 `AI_ACTION_AUDIT`。
- HITL 状态：pending → 处理中（claim 租约）→ executed / failed；取消只在 pending 阶段允许。**失败不会自动重试，租约过期也不会自动重领**；用户需重新发起新动作。`failed`/`cancelled`/`executed` 在 done TTL（24h）内可区分，超过后退化为“不存在或已过期”。
- Redis 异常：`/ai/actions/*` 返回 `Result.fail("系统繁忙，请稍后重试")`（HTTP 200 的 success=false）；chat 工具路径创建 pending 失败返回“确认服务暂不可用，未执行”。Redis 故障不会假装成功，也不会改状态。
- 演示写工具 `favoriteShop` 默认关闭；开启前确认符合生产安全要求。生产不要打开 `sample-enabled`。

> 原则：**代码与 yaml 里不允许出现生产路径或密钥明文**，只允许出现本地开发的默认值。
---

## 5. 图片目录（部署时挂载）

店铺与笔记图片**不再进 git 仓库**（`.gitignore` 已排除 `nginx-1.18.0/html/xiangli/imgs/`）。
目录内容 64.5 MB / 314 个文件（302 张图片，其余为目录占位文件），从 git 里移出是为了仓库瘦身，不是删除数据。

生产部署要求：

1. 准备一个持久化目录（对象存储挂载或宿主机目录）；
2. 设置 `XIANGLI_UPLOAD_DIR` 指向它，并把同一目录挂给 nginx 的 `/imgs/`；
3. 从备份恢复图片（见下），保持原文件名与子目录结构——数据库里存的是 `/imgs/...` 路径，
   改名会让历史数据 404。

本地开发恢复命令（从备份或对象存储拉回）：

```powershell
# 从本地备份恢复（备份目录示例：temp/imgs-backup）
Copy-Item -Recurse -Force ..\temp\imgs-backup\* nginx-1.18.0\html\xiangli\imgs\

# 或从对象存储同步（示例，按实际桶与工具替换）
# aws s3 sync s3://xiangli-imgs/ nginx-1.18.0/html/xiangli/imgs/
```

> 目录为空时服务仍能启动，只是店铺/笔记图片显示为破图；上传接口写入的也是这个目录。
### 5.1 git 体积说明（「图片历史」是什么）

图片曾经被提交进仓库，所以**旧提交里仍有它们**。`git rm --cached` 只让当前版本不再跟踪，
不会动历史，否则老提交就损坏了。

实测（2026-12-13）：

| 项 | 数字 |
|---|---|
| `.git` 目录总大小 | 37.3 MB |
| 其中历史里的图片对象 | 约 34.6 MB（170 个对象） |
| 当前 HEAD 跟踪的图片 | 0 |
| 磁盘工作区图片 | 64.5 MB（仍在，nginx 使用） |

**决策：不重写历史。** 本仓库单人维护，多下载 ~35 MB 换取完整可追溯的提交记录是划算的，
而 `git filter-repo` 会让所有 commit hash 变化、必须 force push、协作者要重新 clone。

将来若开源或多人频繁 clone，再考虑重写，步骤是：先 `git clone --mirror` 备份，
dry-run 确认 `--path nginx-1.18.0/html/xiangli/imgs --invert-paths` 只影响图片，最后 force push。
