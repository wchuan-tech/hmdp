# DeepSeek 能力与成本适配（AI Agent）

> 最后核对：**2026-12-18**（以当时 DeepSeek 官方文档和实际接口为准；能力/价格会变，改模型或升级前请重新核对）
>
> 本文只记录接入相关的结论与差异，不复制大段官方文档。原文链接：
> [Models & Pricing](https://api-docs.deepseek.com/quick_start/pricing/) ·
> [Lists Models](https://api-docs.deepseek.com/api/list-models/) ·
> [Chat Completions](https://api-docs.deepseek.com/api/create-chat-completion/) ·
> [Thinking Mode](https://api-docs.deepseek.com/guides/thinking_mode/) ·
> [Tool Calls](https://api-docs.deepseek.com/guides/tool_calls/) ·
> [JSON Output](https://api-docs.deepseek.com/guides/json_mode/) ·
> [Context Caching](https://api-docs.deepseek.com/guides/kv_cache/) ·
> [Error Codes](https://api-docs.deepseek.com/quick_start/error_codes/) ·
> [Rate Limit](https://api-docs.deepseek.com/quick_start/rate_limit/) ·
> [Change Log](https://api-docs.deepseek.com/updates/)

## 1. 当前模型与接口（2026-12-18 核对）

| 模型名 | 状态 | 上下文 | 最大输出 | Tool Calls | JSON Output | 思考模式 | 核对日期 / 来源 |
|---|---|---:|---:|---|---|---|---|
| `deepseek-flash` | 当前；DeepSeek-V4.1-Flash-1214 | 1,048,576 | 393,216 | 支持（思考/非思考模式均支持；思考+工具需回传 reasoning_content） | 仅 `json_object` | 支持，默认开启；effort low/high/max；支持 text+image | 2026-12-18 / 定价页 + `GET /models` + 实际调用 |
| `deepseek-v4-pro` | 当前；DeepSeek-V4-Pro-0813 | 1,048,576 | 393,216 | 同上 | 仅 `json_object` | 支持，默认开启；effort low/high/max；text | 2026-12-18 / 定价页 + `GET /models` |
| `deepseek-chat` | legacy，文档称 2026-07-24 退役；实测当前仍可用，实际响应 `model=deepseek-flash`（非思考） | 按当前路由到 flash | 按当前路由到 flash | 支持 | 仅 `json_object` | 不支持（非思考） | 2026-12-18 / Change Log + 实际调用 |
| `deepseek-reasoner` | legacy，文档称 2026-07-24 退役；实测当前仍可用，实际响应 `model=deepseek-flash`（思考） | 按当前路由到 flash | 按当前路由到 flash | API 技术上支持，但**本项目适配器不支持**（见 §3） | 仅 `json_object` | 支持 | 2026-12-18 / Change Log + 实际调用 |

实测 `GET https://api.deepseek.com/models`（2026-12-18）只列出 `deepseek-flash`、`deepseek-v4-pro`，均返回 `context_window=1048576`、`max_output_tokens=393216`。

## 2. 接入约定

### 2.1 能力矩阵（不是按模型名写业务分支）

能力集中在 `xiangli.ai.capabilities.*`，由 `agent/ModelCapabilities` 解析；代码只消费布尔/数值能力：

| 字段 | 含义 | 默认预设（可由 yaml 覆盖） |
|---|---|---|
| `supportsTools` | 当前适配器能否安全走 Agent 工具循环 | chat/flash/v4-pro=true；reasoner=false（见 §3） |
| `supportsJsonOutput` | 能否使用 DeepSeek JSON Output（`response_format=json_object`） | 全部 true（仅 `json_object`，不支持 JSON Schema） |
| `supportsReasoning` | 是否支持思考模式 | chat=false；其余 true |
| `maxContextTokens` | 上下文窗口（token） | 当前预设 1,048,576；未知模型 0=未测 |
| `maxOutputTokens` | 单次最大输出 token | 当前预设 393,216；未知模型 0=未测 |

- `xiangli.ai.capabilities.presets.<model>.*` 覆盖对应模型；`xiangli.ai.capabilities.supports-tools` 等全局字段可覆盖当前模型；未知模型按通用 OpenAI 兼容模型（tools=true、reasoning=false、上下文/输出=0）并打 warn。
- **不支持能力的显式处理**：`AgentLoopFlow`/`AiClient.chatWithTools` 在不支持 tools 时，调用模型**之前**抛 `AiException(code=CAPABILITY_TOOLS_UNSUPPORTED)`；开启 json_object 模式且 `supportsJsonOutput=false` 时抛 `CAPABILITY_JSON_UNSUPPORTED`。上层 `AiChatOrchestrator` 仍走既有 `ERROR_REPLY`（`fallback=true`），并把 code 写进 `steps`，不会返回 500。
- **strict 不使用**：`strict` 是 Beta，需要 `base_url=https://api.deepseek.com/beta` 且所有 function 设 `strict:true`；当前 base-url 是正式地址，不启用、不假设支持 JSON Schema 强约束。`tool_choice=required`/指定工具在思考模式下会 400；本项目只用 `auto`。

### 2.2 JSON Output

- DeepSeek 只支持 `response_format={"type":"json_object"}`，不支持 json_schema；**prompt 必须含 "json" 字样**；非 JSON 输出会被替换为空格（可能 content 为空、finish_reason=stop），调用方必须处理空内容。
- 默认保持现有 `.entity(Class)` 结构化转换（不发送 `response_format`）；`xiangli.ai.capabilities.json-object-mode=true` 且 `supportsJsonOutput=true` 时才额外发送 `response_format=json_object`，并确保 prompt 含 json 指令。
- 现有 `chatStructured` 的输出校验/兜底保持不变（护栏、草稿、摘要）。

### 2.3 思考模式与 `reasoning_content`（与旧版文档的差异，务必注意）

- **当前文档（2026-12-18）**：
  - 不带 `tools`：历史 `reasoning_content` 可以不回传；即使传了 API 也会忽略。
  - 带 `tools`：后续请求**必须回传历史所有 `reasoning_content`**（包括没有调用工具的轮次），否则 400。
  - 思考模式下 `temperature`/`presence_penalty`/`frequency_penalty` 无效；`max_tokens` 默认值不同（非思考 8K，思考 64K，`reasoning_effort=max` 时 128K）。
- **Spring AI 1.1.8 现状**：会把响应里的 `reasoningContent` 放进 `AssistantMessage` properties（`OpenAiChatModel` 源码核对），但回填请求时**不会序列化**该字段；因此思考模式 + 工具调用的“必须回传”要求无法由现有框架满足。
- **本项目策略**：
  - `deepseek-reasoner` 预设 `supportsTools=false`（走 Agent 时明确降级），直到实现 reasoning_content 回传；
  - `deepseek-flash` / `deepseek-v4-pro` 预设 `supportsTools=true`，工具调用请求通过 `extraBody` 发送 `thinking:{"type":"disabled"}`（`xiangli.ai.capabilities.disable-thinking-with-tools`，默认 true）以避开思考+工具回传问题；护栏/重写/草稿/摘要等结构化调用默认也关闭思考（`disable-thinking-for-structured`，默认 true），普通非工具对话仍可思考；
  - **任何路径都不把 `reasoning_content` 文本写入 `AiChatMemory`、历史消息、护栏重写消息或返回给用户**；只把 `reasoning_tokens` 计数放入 `AiResponseMetadata`（`ReasoningContentIsolationTest` 覆盖）。

### 2.4 上下文缓存（Context Caching）

- DeepSeek 默认启用磁盘缓存；缓存按前缀单元命中，需要完整匹配已持久化的前缀；命中不保证 100%，缓存构建需要秒级时间，过期时间通常小时到天。
- 响应 `usage` 的计费字段：`prompt_cache_hit_tokens`、`prompt_cache_miss_tokens`（`prompt_tokens = hit + miss`）；`prompt_tokens_details.cached_tokens` 与之对应。
- 本项目提示词顺序（已用 `PromptCachePrefixTest` 锁定）：`AgentDefinition.instructions`（稳定、无时间戳/随机数/请求计数）→【背景】动态上下文（当前店铺/检索结果）→【历史摘要】；动态内容都在静态前缀之后。`AiPromptFactory` 只拼动态上下文。
- 工具定义顺序也保持稳定（本地工具在前，MCP 名单/顺序稳定）；启用/关闭演示写工具会改变工具列表，属于有意的前缀变化（默认关闭，影响为 0）。
- Spring AI 1.1.8 的 `OpenAiApi.Usage` 不保留顶层 `prompt_cache_*` 字段，但保留 `prompt_tokens_details.cached_tokens` 与 `completion_tokens_details.reasoning_tokens`：本项目用 `cached_tokens` 作为命中数、`prompt_tokens - 命中数` 推导未命中数；拿不到时字段为 null（文档“未测”），不编造。
- **多轮工具调用**：工具循环由 `AiClient` 自己驱动（`internalToolExecutionEnabled(false)`，每轮模型响应交给 `TracedToolCallingManager` 执行工具并回填消息），每轮响应的 native usage 在 `AiClient` 内逐轮保留并聚合；最终 `ChatResponse` 的 usage 仍是 `OpenAiApi.Usage`，累加 prompt/completion/total、缓存命中与 reasoning。只要有一轮缺某个成本字段，对应聚合字段就保持 null，不拿部分轮次冒充全量。

## 3. 成本字段与指标

`AiResponseMetadata` 新增可选的 3 个字段（`ChatReply` 7 个字段不变）：

| 字段 | 来源 | 缺失策略 |
|---|---|---|
| `promptCacheHitTokens` | `usage.prompt_tokens_details.cached_tokens`（等同 `prompt_cache_hit_tokens`） | null |
| `promptCacheMissTokens` | `prompt_tokens - 命中数`（仅当命中数与 prompt tokens 都拿到） | null |
| `reasoningTokens` | `usage.completion_tokens_details.reasoning_tokens` | null |

Micrometer 指标：`xiangli.ai.tokens{type=prompt|completion|prompt_cache_hit|prompt_cache_miss|reasoning, model=<xiangli.ai.model>}`（每次模型调用累计：主调用每一轮、护栏/重写都计入）。最终 `ChatReply.metadata`：主调用所有轮次 + 护栏/重写的 prompt/completion/total 相加；缓存命中/未命中与 reasoning 只有在主调用与所有护栏/重写调用都拿到该字段时才相加，否则对应字段为 null。`TOOL_LIMIT`/`TOOL_TIMEOUT` 兜底时也会带上已发生主调用的累计用量（`AiClient.PARTIAL_USAGE_KEY`）。

## 4. 错误码分层与降级

| HTTP / 场景 | `AiException.code` | 分层 | 处理 |
|---|---|---|---|
| 400 请求体格式错误 | `HTTP_400` | 配置/请求错误，不重试 | 上层降级，记录日志/steps（能力错误写 steps） |
| 401 Key 错误 | `HTTP_401` | 配置错误，不重试 | 降级为演示/错误文案 |
| 402 余额不足 | `HTTP_402` | 配置错误，不重试 | 降级并为重启/充值提示人工处理 |
| 413 文件过大 | `HTTP_413` | 请求错误，不重试 | 降级 |
| 422 参数错误 | `HTTP_422` | 请求错误，不重试 | 降级 |
| 408 请求超时 | `HTTP_408` | 可重试 | 上层可降级/可重试；当前无自动重试 |
| 429 限速/并发 | `HTTP_429` | 可重试/可降级 | 上层可降级/可重试；当前无自动重试 |
| 500/503/504 服务器 | `HTTP_5XX` | 可重试/可降级 | 上层可降级/可重试；当前无自动重试 |
| 其他 | `HTTP_ERROR` | 未知 | 降级，记录日志 |

说明：分类用于上层降级、日志和后续重试策略；**当前不自动重试**，见 4.1。429 的账号并发上限（flash 2500 / v4-pro 500）远高于本项目舱壁 16。

### 4.1 失败重试预算

- Spring AI 1.1.8 默认：`spring.ai.retry.max-attempts=10`、`backoff.initial-interval=2000ms`、`backoff.multiplier=5`、`backoff.max-interval` 无上限、`on-client-errors=false`。该 `RetryTemplate` 被 OpenAI ChatModel 使用，**覆盖 chat / structured / 工具循环的每一次底层模型调用**；若保持默认，一个 503 可能被隐藏重试 10 次，远超 25s Agent 预算并占住 Tomcat 线程与 16 个舱壁许可。
- 现配置（2026-12-18）：`spring.ai.retry.max-attempts=1`，防御性 `backoff.initial-interval=500ms`、`multiplier=2`、`max-interval=2s`。`max-attempts=1` 表示失败不重试，直接走既有降级；退避值仅在日后误调大 `max-attempts` 时兜底。
- 单次调用上界：`xiangli.ai.read-timeout-millis` 与 `connect-timeout-millis` 由 `AiHttpClientConfig` 的 `RestClientCustomizer` 真正绑定到 Spring AI 使用的 RestClient（此前只配置未生效）。默认 `read-timeout=20s`、`connect=5s`；公式 `maxAttempts × (readTimeout + backoff) = 1 × (20s + 0) = 20s`，加建连 ≤5s，墙钟最坏约 **25s**，落在 `agentTimeoutMillis=25s` 内。
- 长回答基线实测（2026-12-18，`deepseek-chat`，8082）：约 609 字回答耗时 **3.1s**、`promptTokens=1021 / completionTokens=414`；20s 读超时留足余量。若未来真实长回答 >15s，需重新评估 20s 是否合适，不能盲目压缩。
- 代价（有意取舍）：单次 408/429/5xx 不再自动重试，直接降级；没有隐藏重试换来的稳定性，但避免了重试放大和线程/舱壁长期占用。`max-attempts=1` 时退避配置不会被使用，仅作防御。
- 验证：`AiRetryConfigTest` 加载实际 `application.yaml`，断言 `SpringAiRetryProperties` 的 maxAttempts/backoff，并执行 `RetryTemplate` 断言失败调用只尝试一次；同时验证 timeouts customizer 写入 20s/5s。

## 5. 人工确认（HITL）接入规则

- 配置：`xiangli.ai.actions.sample-enabled` 默认 **false**；开启后才会注册演示写工具 `favoriteShop`（`requiresConfirmation=true`，只写 Redis 演示集合 `xiangli:ai:demo:favorites:{userId}`，不改业务库）。
- 机制：`GovernedToolCallback` 遇到 `requiresConfirmation=true` **不执行**工具，只创建 `PendingAction`（`args` 原样保存），返回需要确认的信息（工具名 + 原样参数 + 动作 ID），并在 `steps` 记录。
- Redis 状态机与 TTL：
  - `pending`：`xiangli:ai:action:{id}`，TTL `pending-ttl-seconds`（默认 300s）；
  - `claimed`（执行中）：claim 用的 Lua 原子校验 pending 原值 → 删除 pending → 写 `xiangli:ai:action:claim:{id}`（TTL `claim-lease-seconds`，默认 60s）与 `xiangli:ai:action:started:{id}`（TTL `done-ttl-seconds`，默认 86400s，用于租约过期后仍能识别“状态未知”）；
  - `executed` / `failed`：执行成功/抛异常后写 `xiangli:ai:action:done:{id}`（独立 TTL `done-ttl-seconds`，默认 86400s），并删除 claim/started；**失败只写 failed + 简短原因，不写“已处理”、不自动重试**，agent 只能重新发起新的 pending 动作；
  - `cancelled`：仅 pending 阶段允许取消，Lua 原子删除 pending、写 done=cancelled；处理中/已终态不允许取消。
- 接口（`/ai/**` 在白名单内，接口内手动校验登录）：
  - `GET /ai/actions/{id}`：仅发起人可读；pending 时返回原样 `toolName/args/createdAt/expiresAt` + `status=pending`；处理中/已处理/已失败/已取消/过期/状态未知分别返回明确失败文案（不改变状态）；
  - `POST /ai/actions/{id}/confirm`：只允许发起人；claim 的 Lua 保证只进入执行一次；执行成功 → `markExecuted` 写 executed；执行异常 → `markFailed` 写 failed，返回“操作执行失败，请重新发起新动作”，不自动重试；成功后 finalize 写回失败会明确提示“操作已执行，但状态记录失败，请勿重复操作”；
  - `POST /ai/actions/{id}/cancel`：只取消 pending，不执行；不能再次确认。
- 成功/失败/取消写审计日志 `AI_ACTION_AUDIT`（userId、actionId、tool、args 摘要、结果），失败路径也写；不打印完整参数/Key。
- 租约过期：claim 键过期但 started 仍在时，再次 confirm 返回“该操作执行状态未知，禁止自动重试；请重新发起新动作”，**不自动重领写操作**；pending 5 分钟过期后，只要 done 仍在（24h），仍提示已处理/已失败/已取消而非“不存在”。
- Redis 异常：`view/claim/cancel/finalize` 统一捕获 `DataAccessException`，返回 `ActionResult` 失败“系统繁忙，请稍后重试”并 `log.warn`（只记 actionId/tool/userId/异常类）；`/ai/actions/*` 三接口 controller 再兜底；`create` 失败由 `GovernedToolCallback` 返回“确认服务暂不可用，未执行”，不创建动作、不执行工具。
- 安全：agent 没有确认工具，无法自动确认；工具拦截在 `GovernedToolCallback`，确认后绕过拦截只发生在 Controller 的原子领取路径；禁止在没有确认机制的情况下新增写业务工具。MCP 启用后默认 `requiresConfirmation=true`，仅 `xiangli.ai.mcp.trusted-readonly-tools` 命中的原始工具名按只读放行（默认空名单 = 全部确认）。

## 6. 已知限制 / 未测

- **思考模式 + 工具**：Spring AI 1.1.8 不回传 `reasoning_content`，本项目选择 `deepseek-reasoner` 工具链路降级 / 当前模型工具调用关闭思考；完整思考+工具支持需要自定义协议层（未做）。
- **缓存命中**：依赖 DeepSeek 服务端前缀持久化，best-effort；本项目只记录 API 返回的命中/未命中 token，不保证命中率；未做按用户 `user_id` 的 KVCache 隔离（当前未传 `user_id`）。
- **HITL 残留边界**：租约过期但执行方未 finalize 时只返回“状态未知”，不会自动重领或自动写 failed（需要人工重新发起）；failed 后不会自动重试，只能重新发起新动作；done TTL 默认 24h，超过后再次 confirm 会退化为“不存在或已过期”；Redis 故障时 `/ai/actions/*` 返回“系统繁忙，请稍后重试”，不会假装成功。
- **MCP 信任边界**：MCP 默认关闭；启用后未列入 `trusted-readonly-tools` 的工具默认需要确认。`trusted-readonly-tools` 是显式信任名单，命中原始工具名即按只读直接执行，启用前必须逐个核对工具是否真的无写副作用；include/exclude 仍按原始工具名匹配，重命名规则不变。
- **多轮工具调用成本字段（已修复；残留边界如下）**：Spring AI 1.1.8 内置循环用 `UsageCalculator.getCumulativeUsage` 累加 usage 时会丢 native usage（修复前多工具手测主调用累计 promptTokens=4634、completion=207，而 cache 字段只合并到护栏那次调用的 0/866）。现已改为 `AiClient` 自己驱动工具循环并逐轮聚合 native usage，单测覆盖多轮缓存/推理累加、工具轨迹/上限/returnDirect 与护栏合并。残留边界：① 任一轮响应缺 `cached_tokens` 或 `reasoning_tokens` 时，对应聚合字段保持 null；② 顶层 `prompt_cache_hit_tokens`/`prompt_cache_miss_tokens` 仍不保留，未命中由 `prompt_tokens - cached_tokens` 推导；③ `returnDirect` 与 `TOOL_LIMIT`/`TOOL_TIMEOUT` 兜底路径的 metadata 由单测覆盖，真实模型是否触发取决于工具配置与模型行为。
- **多轮工具调用成本字段修复验证（2026-12-18 真实手测）**：同一多工具问题（3 次工具调用 + 护栏，`deepseek-chat`）分别请求旧实例 8082 与新代码临时实例 8083：旧实例 `promptTokens=4905 / promptCacheHitTokens=0 / promptCacheMissTokens=1065`（缓存字段仅有护栏那次），新实例 `promptTokens=4913 / promptCacheHitTokens=2304 / promptCacheMissTokens=2609`（命中+未命中=promptTokens，且与 `xiangli.ai.tokens` 指标一致）。该次默认非思考模型未返回 `reasoning_tokens`，新实例 `reasoningTokens` 保持 null；`reasoning` 聚合逻辑由单测覆盖。
- **推理 token**：`completion_tokens_details.reasoning_tokens` 在非思考/旧响应中可能缺失，缺失时字段为 null，文档标记“未测”。
- **JSON Schema 强约束**：无；JSON Output 仅 `json_object`，非 JSON 输出可能被替换为空格。
- **strict**：未启用（需要 `/beta` 与全量 function strict；属于 Beta）。
- **价格**：仅引用官方价格页，不在代码中固化价格或计费；缓存命中/未命中价格以官方为准。
- 模型列表/legacy 可用性可能随服务端升级变化（当前 `deepseek-chat`/`deepseek-reasoner` 实测仍可用但文档已标退役）；切换前请重新核对并更新能力预设、跑真实 Key 手测。
