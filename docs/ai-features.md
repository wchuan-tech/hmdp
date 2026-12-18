# AI 能力（助手对话 / 探店文案 / 评价摘要）

> 最后核对：2026-12-13

> 场景包括**右下角助手小窗对话**、**图片理解**、**写笔记时生成草稿**、**把店铺评价汇总成优点/槽点**。
> 走 OpenAI 兼容的 `/chat/completions` 协议，默认接 DeepSeek，换 OpenAI / 通义 / 本地
> vLLM 只改 `base-url` 和 `model`。
> DeepSeek 能力矩阵、缓存字段、错误码分层与人工确认规则见 [ai-deepseek.md](ai-deepseek.md)。
>
> **没有 Key 也能跑**：接口自动降级为规则兜底，页面不会白屏。
> Key 只从环境变量读取（`XIANGLI_AI_KEY`），不落配置文件、不进仓库、不返回给前端。

---

## 1. 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| `POST` | `/ai/chat` | 助手对话（多轮），可带当前店铺 id |
| `POST` | `/ai/blog/draft` | 按店铺信息 + 关键词生成笔记草稿 |
| `GET` | `/ai/shop/{id}/summary` | 评价摘要，`?refresh=true` 跳过缓存 |
| `GET` | `/ai/status` | 只返回 `{mode: live\|demo, model}`，**不返回 Key** |

**对话**

```http
POST /ai/chat
Content-Type: application/json

{"messages":[{"role":"user","content":"这家店人均多少？"}],"shopId":1}
```

```json
{"success":true,"data":{
  "reply":"临桂区评分最高的是这两家，并列 4.5 分：\n- 酷歌KTV(桂林临桂万达广场店)：人均 48 元\n- 红馆娱乐：人均 51 元",
  "fallback":false,
  "sources":["酷歌KTV(桂林临桂万达广场店)","红馆娱乐"],
  "links":[
    {"type":"shop","id":9,"name":"酷歌KTV(桂林临桂万达广场店)","url":"#/shop/9"},
    {"type":"shop","id":12,"name":"红馆娱乐","url":"#/shop/12"}
  ]
}}
```

请求默认最多 60 条（含当前问题），历史按 token 预算整轮裁剪，`role` 只接受 `user` / `assistant`
（`system` 由服务端拼，前端传来的会被忽略）。`links` 是可点击跳转的实体，见 3.6。

**图片理解**

先用已登录用户的 `POST /upload/blog` 上传图片，再将上传返回的 `/blogs/u{用户ID}/{UUID}.jpg|png` 地址放入聊天请求的 `imageUrls`，每轮最多 3 张。服务端只读取当前登录用户目录下经过上传端重新编码的图片，单张最大 5 MB。生产环境需要配置 `XIANGLI_AI_VISION_MODEL` 为当前 OpenAI 兼容服务端支持图像输入的模型名；未配置时，图片请求会安全降级并提示尚未启用视觉模型。

```json
{"messages":[{"role":"user","content":"这张菜单上有什么菜？"}],"imageUrls":["/blogs/u42/11111111-1111-1111-1111-111111111111.jpg"]}
```

**评测回放**

将脱敏用例按 JSONL 一行一条维护在 `docs/ai-evaluation-cases.jsonl`，使用 `expect.contains` 和 `expect.containsAny` 声明可复现的基础断言。应用配置好模型后，在仓库根目录执行：

```powershell
python tools/ai-eval-replay.py --base-url http://127.0.0.1:8082 --output ai-eval-report.json
```

工具会依次回放到 `/ai/chat`，记录回复、延迟、fallback 和通过率到 JSON 报告。退出码为 0 表示所有断言通过。该轻量回放用于回归比较，不替代人工质量、安全性与事实性审核；模型输出会随供应商和模型版本变化。

**持久化会话记忆**

本地默认使用有界 LRU，行为与现有配置兼容。Docker Compose 生产环境启用 Redis 后端和 30 天闲置 TTL，历史与摘要进度共享同一个会话记录，Redis AOF 配置确保重启恢复。只有登录用户会写入服务端记忆，会话键按用户 ID 命名空间隔离；匿名会话继续使用请求回放历史。裸机部署可设置 `XIANGLI_AI_MEMORY_ENABLED=true`、`XIANGLI_AI_MEMORY_STORE=redis`。`conversationId` 仍由调用方生成，服务端限制长度和字符集。

**生产向量检索**

默认继续使用本地 SimpleVectorStore，便于开发和无额外服务的测试。Docker Compose 提供独立的 pgvector PostgreSQL，不与业务 MySQL 混用；配置 `XIANGLI_AI_EMBEDDING_ENABLED=true`、`EMBEDDING_API_KEY` 和兼容 embedding 的 `EMBEDDING_BASE_URL` 后，应用使用共享 pgvector 表保存店铺向量，并把增量水位存入同一 PostgreSQL。默认模型 `bge-m3` 的向量维度为 1024，如更换模型必须同步配置 `XIANGLI_AI_VECTOR_DIMENSIONS`。重建仍通过受保护的 `POST /ai/admin/reindex` 触发，不会在应用启动时自动调用 embedding 服务。生产环境必须覆写 Compose 中仅用于本地开发的 `VECTOR_DB_PASSWORD`。

**生成草稿**

```http
POST /ai/blog/draft
Content-Type: application/json

{"shopId":1,"keywords":"适合带娃、人均不贵","style":"轻松"}
```

```json
{"success":true,"data":{
  "title":"湘城小院(临桂店)探店小记",
  "content":"在桂林·临桂区逛到这家「湘城小院(临桂店)」，人均大概 67 元……",
  "fallback":true,
  "note":"未配置 AI Key，已用模板生成"
}}
```

**评价摘要**

```http
GET /ai/shop/1/summary
```

```json
{"success":true,"data":{
  "summary":"共 4 条评价（未配置 AI Key，已按评价条数统计）",
  "pros":["照片拍得真好看，求具体地址～"],
  "cons":[],
  "fallback":true,
  "cached":false,
  "commentCount":4
}}
```

`fallback=true` 表示这次没走真实模型（没配 Key / 超时 / 返回格式异常），前端据此显示提示语而不是当成功展示。

---

## 2. 开启真实模型（Key 只走环境变量）

```powershell
# 必须在「启动应用的同一个 shell」里设置，JVM 启动时读取
$env:XIANGLI_AI_KEY = 'sk-xxxx'
mvn spring-boot:run
```

`application.yaml` 里写的是占位符，**仓库里没有任何真实 Key**：

```yaml
xiangli:
  ai:
    api-key: ${XIANGLI_AI_KEY:}
```

也可以放到仓库根目录的 `xiangli-amap-key.yaml`（已 gitignore）：

```yaml
xiangli:
  ai:
    api-key: sk-xxxx
```

三条约束：

1. **不落盘到仓库**：`.gitignore` 已忽略 `xiangli-amap-key.yaml`；
2. **不回显**：日志不打 Key，`/ai/status` 只返回 `mode` 和 `model`；
3. **不经过前端**：浏览器只知道「在线 / 演示」，拿不到任何凭据。

`application.yaml` 里的默认配置：

```yaml
xiangli:
  ai:
    enabled: true
    base-url: https://api.deepseek.com
    api-key: ${DEEPSEEK_API_KEY:${XIANGLI_AI_KEY:}}
    model: ${XIANGLI_AI_MODEL:deepseek-chat}
    connect-timeout-millis: 5000
    read-timeout-millis: 30000
    summary-cache-seconds: 21600
    comment-limit: 30
    comment-max-chars: 120
```

换供应商只改两行：

| 供应商 | base-url | model |
|---|---|---|
| DeepSeek | `https://api.deepseek.com` | `deepseek-chat` |
| OpenAI | `https://api.openai.com/v1` | `gpt-4o-mini` |
| 通义 | `https://dashscope.aliyuncs.com/compatible-mode/v1` | `qwen-plus` |

---

## 3. 四条设计原则

### 3.1 AI 是增强项，不能成为单点故障

所有异常都在服务层吞掉并降级：

```
没有 Key        → 模板文案 / 评价统计
调用超时 / 5xx  → 同上，日志 warn
返回不是 JSON   → 尝试「首行标题 + 其余正文」解析，仍失败则模板
```

接口永远返回 HTTP 200 + `fallback=true`，前端不会因为模型挂了而白屏。

> 这一点是 AI 功能最容易被忽略、但线上最致命的：**大模型是外部依赖，可用性远低于你自己的服务**。

### 3.2 能缓存就缓存

店铺评价变化很慢，按店缓存 6 小时（`ai:shop:summary:{shopId}`）。命中时返回 `cached=true`，延迟从秒级降到毫秒级，也省钱。

缓存只存**成功结果**：兜底结果不写缓存，避免一次故障把错误内容固化 6 小时。

### 3.3 上下文要克制

- 只喂 `commentLimit=30` 条评价（按点赞数排序）
- 每条截断到 `commentMaxChars=120` 字
- 店铺信息只给必要字段（名称/商圈/人均/营业时间/评分）

一次调用大约 1.5k token，成本和延迟都可控。喂全量评价既超上下文也没必要。

### 3.4 Key 不进仓库

配置里写 `${DEEPSEEK_API_KEY:${XIANGLI_AI_KEY:}}`，运行时用环境变量注入；本地放 `xiangli-amap-key.yaml` 并 gitignore。

> 初始化脚本 `tools/run-with-ai-key.ps1` 会从 **User 作用域**读一次 Key 注入当前进程——
> 因为本会话的进程环境是登录时固定的，之后新设的用户级变量不会自动出现在子进程里。
> 脚本只打印长度，不打印内容。

### 3.5 检索：关键词为主，向量补位

**问题**：纯对话的助手只是个「嘴」，问「临桂区评分最高的 KTV 是哪家」它只能答
「我没有实时数据」——因为模型看不到数据库。

**主路径仍是关键词检索**（便宜、可解释、零额外组件）：

```
用户问题
  ↓ 抽取「区域 + 品类」两个要素（关键词表匹配，不做分词）
  ↓ 有要素才查库：WHERE area LIKE ? AND (name LIKE ? OR type_id = ?)
  ↓ 按 score DESC, comments DESC 取前 5
  ↓ 拼成【数据检索结果】上下文
  ↓ 连同对话历史发给模型，要求「优先依据检索结果回答」
```

三条规则写进了 system prompt：

1. 有【数据检索结果】→ 必须据此回答，带上店名和评分；
2. 写着「没有查到」→ 如实说没查到，建议换区域/关键词，**不许编造店名**；
3. 没有检索结果（比如只问「有什么好吃的」）→ 按常识回答，不确定就说不确定。

**多轮承接**：抽取「区域 + 品类」时会**回看最近 3 条用户发言**（`CONTEXT_WINDOW`）。
用户第二轮常说「5 个人、人均 20」，主题还在上一句——只看最后一句就检索不到任何东西。

**向量只做补位**（`xiangli.ai.embedding.enabled=false` 默认关闭）：

| 规则 | 行为 |
|---|---|
| 关键词命中 ≥ 3 家 | 直接用，**不调 embedding**（省一次调用和几百毫秒） |
| 命中不足 3 家 | 用用户最后一句做 embedding，`topK=5`，按 `shopId` 去重后补齐 |
| 合并后 | 仍限 5 家，`sources` / `links` 生成逻辑不变（链接只来自真实记录） |
| embedding 超时/异常 | 1.5 秒超时，静默跳过，主链路照常回答 |
| 正在看某家店 | 不补位（用户问的是这家店，不需要再推荐别的） |

**索引**：一家店一个 `Document`（`id = shop-{shopId}`），内容拼接
`name + area + 类型名 + 地址 + 评分 + 人均 + 评价数 + 营业时间`，元数据带 `shopId`。

- `POST /ai/admin/reindex?limit=N`：增量重建，按 `tb_shop.update_time` 水位只处理变更行；
- 配了 `xiangli.ai.reindex-token` 就必须带 `X-Reindex-Token`（对齐店铺同步的 sync-token 做法）；
- 默认**不在启动时自动全量嵌入**：会拖慢启动、烧 token；
- 库里已删除的店会从索引里移除；
- 重建接口有超时保护（默认 60 秒）与「已有任务在执行」保护，embedding 服务不可达时**不会挂住请求**。

**为什么只用 `SimpleVectorStore`**：进程内 + 落盘 JSON（`data/vector/`，已 gitignore），
零额外组件，和项目「一条命令跑起来」的风格一致。边界也明确：

- 单机、进程内，**多实例之间不共享**；
- 数据量上限取决于内存，几万家店以内没问题；
- 重启从 JSON 文件加载；文件损坏会当成空库重建。

**诚实说明**（没有做的部分）：

- 没有 rerank，没有分块，没有「关键词 + 向量」的分数融合，只是「关键词不够时向量补几个」；
- 没配 embedding 时退回纯 SQL：功能不缺失，只是召回弱一些；
- **向量召回效果未实测**：本机没有可用的 embedding 服务（DeepSeek 无 `/embeddings`），
  只验证了「不可达时降级」这条路径。

**关键词表在哪**：`AiServiceImpl` 里的 `AREA_WORDS` / `KEYWORD_WORDS` / `TYPE_WORDS`。

**返回值**：`ChatReply.sources` 带参考店铺名，`ChatReply.links` 带可点击链接（见 3.6）。

实测：

| 场景 | 结果 |
|---|---|
| 临桂区评分最高的 KTV 是哪家 | 关键词 5 家，答出酷歌 KTV、红馆娱乐（均 4.5） |
| 临桂区有螺蛳粉店吗 | 关键词 1 家，答出柒点螺蛳粉（4.5、人均 9 元） |
| 临桂区评分最高的火锅店 | 关键词 0 家，如实说没查到并建议换词 |
| embedding 开启但服务不可达 | 对话 1.2 秒正常返回；`/ai/admin/reindex` 20 秒返回 `{"timeout":true}`，不挂住 |

### 3.6 回复带可点击链接

**目标**：助手提到某家店时，用户能直接点进去看详情，不用自己去搜。

**关键取舍：链接不让模型生成。** 模型很容易编出不存在的 id 或错误的 URL，
所以它只负责「说人话」，链接由后端按**这次检索到的真实记录**拼出来：

```java
links.add(new ChatLink("shop", shop.getId(), shop.getName(), "#/shop/" + shop.getId()));
```

`url` 用的是前端 hash 路由（与 `app.js` 的 `#/shop/{id}` 一致），点一下就是站内跳转，
不需要整页刷新。

**前端两种呈现**：

1. **正文内联**：回复里出现的店名自动变成橙色下划线链接；
2. **气泡下方**：一排「店名 ›」小胶囊，方便模型改写店名（比如只写“酷歌”）时也能点。

实现上刻意**不用 innerHTML 拼接**，而是 `textContent` + `createTextNode` + `appendChild`：
店名里有括号、`·` 甚至引号，走字符串替换很容易出现转义/XSS 问题。
匹配时按店名长度倒序，避免「红馆」先匹配掉「红馆娱乐」的一部分。

**交互**：点链接后小窗自动收起，直接落到店铺详情页；对话历史保留，再点开还能接着聊。

**扩展**：`ChatLink.type` 已经预留，后面要加「笔记」「用户」只需再拼一种 url。

---

### 3.7 单 Agent：不做路由（L4）

**定位**：所有对话走同一条链——带工具的 Agent，由模型自己决定要不要查库。
没有「先判意图、再走三条路」这一层了。

换来的：少一层决策、少一份需要持续维护的硬编码词表。

**代价（明确接受，不粉饰）**：

1. 寒暄类问题也要带工具 schema（3 个工具的 JSON Schema 每次都在 prompt 里）；
2. 多问句/规划类问题不再有「先拆步骤再执行」的结构，靠模型一次带多次工具调用完成，复杂问题可能不如 Plan 流程周全；
3. `mode=plan` 的演示入口消失（字段保留，但只回一条弃用提示）；
4. 模型有可能对「你好」也调一次工具——实测 3 次均未调用，但这是模型行为，不是代码保证。

**为什么删路由**：旧规则有两个已知误判——

- `？？`：`count('?') + count('？')` 把连续两个问号算成两个问句，直接判成 `PLAN_EXECUTE`；
- `哪一家`：词表里写的是 `哪家`，用户说「哪一家店更好」匹配不到，反而落回 `SIMPLE`。

路由的唯一收益是「寒暄不查库、省一次调用」，这部分现在由模型自己决定是否调工具来承担；
代价是每次请求都带工具 schema。这是一笔明确的交换，不是免费的午餐。

**单路径**（`AiChatOrchestrator#chat`）：

```
空消息  → GREETING
无 Key  → DEMO_REPLY（fallback=true）
舱壁满  → BUSY_REPLY（fallback=true）
其余    → prepare()：检索 + 语义补位 + 系统提示 + 历史压缩 + 预生成 links
        → AgentLoopFlow#run()：框架 tool calling，模型自己决定调不调工具
        → assemble()：links / sources / steps / route
```

`prepare()` 保留，但口径变了：它是「上下文预加载」，不再服务分流。
删了它，回答质量会下降（推荐类问题就没有预检索的店名可依据）。

**`route` 改成事后标签**：`toolCalls > 0 → AGENT`，否则 `SIMPLE`。
前端 `AI_ROUTE_LABEL` 一行没改：`SIMPLE` 不显示角标，`AGENT` 显示「单 Agent 循环（N 步）」。
有一个可见变化要知道：以前「看单店问答」按规则强行标 `AGENT`（即使没调工具），
现在如实标 `SIMPLE`，角标会消失——这不是 bug，是标签从「事前决策」变成「事后事实」。

**`mode` 参数已废弃**：字段保留（删了会破坏外部调用方），传 `plan` 不报错、不改路径，
只在 `steps` 里加一条「mode=plan 已废弃，统一走 Agent」，方便旧演示脚本自证行为变化。

**Agent 循环**（`AgentLoopFlow` + `TracedToolCallingManager`）由 Spring AI 框架驱动：

```
用户问题 → 模型返回 assistant.tool_calls
        → 框架执行工具，回填 role:"tool" 消息
        → 递归再问模型（直到没有 tool_calls）
        → 最终文本回答
```

一次真实往返（`shopDetail`）：

```
assistant: { content: "我查一下", tool_calls: [{ id:"call-1", name:"shopDetail", arguments:"{\"shopId\":2}" }] }
tool:      { role: "tool", tool_call_id: "call-1", content: "麦当劳…｜评分 4.2｜人均 27 元" }
assistant: { content: "麦当劳的营业时间是 09:00-22:00…" }
```

框架 tool calling 的往返形状与钩子（A 记轨迹 / B 限次数）没有变，详见 3.6；
这里只强调：**上限/超时不再丢已查数据**（T-01）——到预算后由 `AgentTrace#partialAnswer`
把最后一条工具结果交回给用户，而不是整段降级成「我有点忙」。

**工具集**（`AiToolBox`，全部只读，`@Tool` 注解）：

| 工具 | 参数 | 返回 |
|---|---|---|
| `searchShop` | `keyword` / `area` | 最多 5 家店（评分、人均、地址） |
| `shopDetail` | `shopId` | 单店详情 |
| `hotBlogs` | — | 热门笔记 + 所属店铺 |

工具返回纯文本（`PlainTextToolResultConverter` 透传），命中的 `Shop` 通过 `ToolContext` 旁路收集，
链接永远来自真实记录。

**实测**（DeepSeek，真实 Key，2026-12-14，改造后）：

| 输入 | route | 工具调用 | 耗时（多次样本） | links |
|---|---|---|---:|---:|
| 你好 | SIMPLE | 无 | 0.47s / 0.53s / 0.76s | 0 |
| 推荐临桂区评分高的店 | SIMPLE | 无（上下文已带 5 家店） | 0.76s | 5 |
| 这家店营业时间是几点（shopId=2） | SIMPLE | 无（上下文已够） | 0.43s / 0.49s / 0.50s | 1 |
| 帮我查一下店铺 id 2 的营业时间和评分 | AGENT | `shopDetail` ×1 | 0.90s | 1 |
| 最近最火的探店笔记有哪些 | AGENT | `hotBlogs` ×1 | 1.30s / 1.39s / 1.66s | 5 |
| 临桂一日游怎么安排？中午吃什么？（`mode=plan`） | SIMPLE | 无 | 0.85s | 5 |

**成本对比**（旧数据取自本文改造前的记录；没有真实测量的格子写「—」，不编）：

| 输入 | 旧 route | 旧耗时 | 新 route | 新耗时 |
|---|---|---|---:|---|---:|
| 你好 | SIMPLE | — | SIMPLE | 0.47~0.76s |
| 推荐临桂区评分高的店 | AGENT（规则判定） | — | SIMPLE | 0.76s |
| 这家店营业时间是几点（shopId=2） | AGENT（规则判定，未调工具） | 3.8s | SIMPLE | 0.43~0.50s |
| 帮我查一下店铺 id 2 的营业时间和评分 | AGENT | 1.7s | AGENT | 0.90s |
| 最近最火的探店笔记有哪些 | AGENT | 2.4s | AGENT | 1.30~1.66s |
| 临桂一日游怎么安排？中午吃什么？ | PLAN_EXECUTE | 4.9s | SIMPLE | 0.85s |

> 任务里提到的 0.6s / 0.9s / 1.1s 在当前文档中没有对应的测量记录，因此没有采用；
> 表里的旧值只使用本文确实写过的 3.8s / 1.7s / 2.4s / 4.9s。
> 耗时是单次请求的墙上时间，受网络与模型排队影响，样本数见「多次样本」列。


### 3.8 舱壁隔离：AI 慢调用不能拖垮全站

**问题**：一次 AI 对话 0.6~5 秒，Tomcat 只有 500 个工作线程。
几十个并发 AI 请求就能把线程池占满，店铺、订单这些核心接口跟着排队——
**一个功能拖垮全站**。

**做法**：给 AI 调用加一道「舱壁」（Semaphore），拿到许可才允许调用模型，拿不到立刻降级。

```java
// AiServiceImpl.chat
if (!aiBulkhead.tryAcquire()) {
    return new ChatReply(BUSY_REPLY, true, ..., "舱壁已满（2/2），直接降级");
}
try {
    ...
} finally {
    aiBulkhead.release();
}
```

三个关键选择：

| 选择 | 原因 |
|---|---|
| **快速失败，不排队** | 排队会占着 Tomcat 线程，RT 越拖越长；立刻返回反而用户体验更好 |
| **默认 16 个许可** | 16 × 5 秒 = 80 线程秒，只占 500 线程的 3% |
| **对话与历史压缩共用许可** | 历史摘要在对话舱壁内执行，店铺点评摘要和草稿是独立接口 |

**配置**：

```yaml
xiangli:
  ai:
    bulkhead:
      max-concurrent: 16   # 同时调用模型的上限
      wait-millis: 0       # 0 = 立即拒绝；>0 表示最多等这么久
```

**降级时的返回**：`fallback=true`，文案是「现在问的人有点多，我先歇口气～」。
前端已有的降级展示逻辑直接复用，不需要改。

**指标**（`/actuator/metrics` 可查）：

| 指标 | 含义 |
|---|---|
| `xiangli.ai.inflight` | 当前正在调用模型的请求数 |
| `xiangli.ai.rejected` | 因舱壁满被拒绝的累计次数 |

**实测**（把 `max-concurrent` 临时调成 2 便于触发）：

| 场景 | 结果 |
|---|---|
| 10 个并发 Plan 请求 | 2 个真实调用、**8 个立即降级**，总耗时 6.5s |
| 舱壁占满时的第 3 个请求 | **6 ms** 返回降级文案 |
| 舱壁占满时打 `/shop/1` | **12 ms**，200，完全不受影响 |
| 释放许可后再请求 | 835 ms，恢复正常 |

对照组才是重点：**不加舱壁时，这 10 个请求会同时占住 10 个线程各 5 秒**，
而现在最多只占 2 个（生产是 16 个）。

---
### 3.9 服务端会话记忆（ChatMemory）

**现状的两条路**：

| 模式 | 历史从哪来 | 适用 |
|---|---|---|
| 前端回放（默认） | 前端最多回放 40 条，后端按预算选取完整轮次，不调用摘要模型 | 无状态、任意实例都能服务 |
| 服务端记忆 | 前端只传 `conversationId` + 最新一句话，历史由服务端持有 | 需要跨刷新/跨设备保持上下文 |

**开关与配置**（默认关闭，关闭后仍按预算裁剪）：

```yaml
xiangli:
  ai:
    memory:
      enabled: false        # 总开关
      max-messages: 40      # 摘要来源的原文上限，不等于送入模型的条数
      max-conversations: 1000  # 最多同时保留多少个会话，LRU 淘汰
```

**接口变化**：`POST /ai/chat` 增加可选字段 `conversationId`（≤64，`[A-Za-z0-9_-]`）；
`DELETE /ai/chat/{conversationId}` 清空记忆（需登录，未登录返回 401）。

**三个实现约定**：

1. **只写一问一答**：Agent 循环的中间轮次、工具 observation、格式纠正文本都不落库；
2. **只写成功**：`fallback=true`、舱壁拒绝、无 Key、异常四条路径都不写，
   否则下一轮模型会把「我这会儿有点忙」当成自己说过的话；
3. **有界**：`MessageWindowChatMemory` 截断窗口，仓库层 `LruChatMemoryRepository`
   用 access-order 的 `LinkedHashMap` 做容量上限，超过 `max-conversations` 淘汰最久未使用的会话。
   Spring AI 自带的 `InMemoryChatMemoryRepository` 是无界 Map，线上被刷 id 就是内存泄漏，所以没用它。

**多实例会分裂**：记忆是进程内 Map，两台实例各记各的，同一个 conversationId 打到不同实例会「失忆」。
切换到共享存储时，需同时保存原文、窗口偏移量、历史摘要和已覆盖条数。

**前端**：首次发消息时生成 `crypto.randomUUID()`，点「新对话」重新生成。

---
### 上下文管理：token 预算 + 摘要压缩

Chat Completions 的每次请求独立。应用按[会话状态指南](https://platform.openai.com/docs/guides/conversation-state)
自行回放历史，按[消息角色](https://platform.openai.com/docs/guides/text)区分服务端指令和对话内容。
不使用 Conversations API 或 `previous_response_id`。固定 10 条消息大约能放 5 轮，
但当前问题也会占一条，还可能留下没有问题的回答。长短问答占用不同，固定条数既浪费空间又不能控制费用。

`HistoryCompactor` 过滤未知角色、空白和开头残缺的回答，同角色相邻消息用换行合并。
`TokenEstimator` 对非 ASCII 码点按 1 个 token、ASCII 按每 4 个字符 1 个 token 向上取整，每条加 4。
[OpenAI Cookbook](https://cookbook.openai.com/examples/how_to_count_tokens_with_tiktoken) 说明了模型与工具格式带来的估算偏差。
这里估算的是首次发送的消息，不含工具定义、后续工具结果和独立摘要调用，不能据此推算精确账单。

默认可用预算为 `floor((8000 - 1024) × 0.85) = 5929`。先计入唯一的 system 消息（Agent 规则、
检索背景、可选的 `【历史摘要】`）和当前问题，再从后向前加入完整问答。三条硬规则如下。

1. 默认保留最近 4 轮完整问答。必留内容超预算时记录告警并继续发送。每条历史原文限 2000 个码点，截断标记 `…(已截断)` 计入上限。
2. 当前问题始终排在最后，保留全文。系统指令、检索背景和已有摘要不参与历史淘汰。
3. 只有完整的 user 和 assistant 配对才能进入历史。剩余空间允许时，保留超过 4 轮的原文。

开启 `memory.enabled`、提供会话 ID 且启用摘要时，超预算或即将移出原文窗口的旧轮次进入摘要。
按 `(conversationId, upToMessageCount)` 复用结果。该计数包含窗口移出的消息，窗口滚动后只提交旧摘要和新增待压缩的问答。
原文、偏移和摘要一起清空或按 LRU 淘汰。摘要模型每次请求最多调用一次，与主对话共用舱壁许可。
超时（默认 3000 ms）、异常、空响应或执行器繁忙时，保留已有摘要，按整轮截断。估算失败时只保留必要上下文。
`steps` 中的「摘要：已压缩 N 条」表示本次用摘要代替的消息条数，复用也会显示，生成日志仅在更新时记录。

#### 改造前后同题实测

2026-12-14，本机请求非流式 `POST /ai/chat`，使用真实 DeepSeek Key 和合成数据。
每个版本先预热，再对每组串行请求 3 次，表中为收到 HTTP 响应头的耗时中位数。
这包含完整答案生成时间，模型流式首 token 耗时未测（—）。每轮问答各 300 个汉字，末尾追加「只回复好」，
未传会话 ID，按两版前端分别回放最后 10 和 40 条，测量纯裁剪路径。估算含 Agent 规则和默认背景。

| 已完成轮数 | 旧版估算 token | 新版估算 token | 旧版完整轮数 | 新版完整轮数 | 旧版 HTTP 首字节 | 新版 HTTP 首字节 |
|---:|---:|---:|---:|---:|---:|---:|
| 5 | 3191 | 3491 | 4 | 5 | 1078 ms | 767 ms |
| 10 | 3191 | 5923 | 4 | 9 | 1169 ms | 794 ms |
| 30 | 3191 | 5923 | 4 | 9 | 984 ms | 950 ms |

旧版另带一条孤立回答，新版丢弃孤立回答。三组中位数均未劣化超过 30%。样本小，不能外推到工具调用或摘要生成的延迟。

单独开启服务端记忆后，首轮告知店名「青杉小馆」，第 2 至 9 轮各发送 720 个字符的偏好备注。
第 9 轮生成摘要（6 条，1394 ms），第 10 轮复用摘要并正确复述店名（922 ms）。另将预算设为 800、
预留 64、安全余量 15%、保留 1 轮、摘要最多 60 字，可用 625 token。第三问保留上轮并压缩前 2 条，正确复述店名。按 60 字摘要上限估算，第三问最多 609 token。
将摘要超时临时降到 1 ms 后，日志出现 TimeoutException，接口仍返回 200、`fallback=false` 和正常答复。
以上临时参数仅用于测试。配置与代价见[运维清单](ops-checklist.md)。

### 3.10 MCP 外部工具接入

**目标**：通过 MCP 协议把外部 server 暴露的工具接进 Agent，和本地三个工具同权。

**默认关闭**。MCP server 是外部进程或远端服务，接进来等于把它的能力当作本机能力——
工具能查什么、能改什么，取决于那个 server 的实现，所以默认不开是对的默认值。

```yaml
xiangli:
  ai:
    mcp:
      enabled: false                 # 总开关
      command: node                  # 启动外部 server 的命令
      args: ["../tools/mcp/demo-server.js"]
      request-timeout-seconds: 5     # 单次请求超时
      initialization-timeout-seconds: 5
```

**连接方式选了 stdio**：本地起一个子进程，JSON-RPC 走 stdin/stdout。
理由：不依赖任何远端服务、离线可复现、进程随应用退出。

复现方式：

```powershell
# 1) 仓库自带的演示 server（只用 node 内置模块）
node tools/mcp/demo-server.js

# 2) 打开开关后启动应用
$env: XIANGLI_AI_MCP_ENABLED = "true"
pwsh -File tools/run-with-ai-key.ps1 -Port 8082

# 3) 问一句让它调外部工具
POST /ai/chat {"mode":"agent","messages":[{"role":"user","content":"用 shopPitch 工具给「海底捞」写一句推荐语"}]}
```

**为什么不走 Spring AI 的 MCP 自动配置**：`spring.ai.mcp.client.*` 会在启动时建立连接，
server 起不来就可能拖住启动。这里改用手动懒加载（`McpToolProvider`）：

| 行为 | 实现 |
|---|---|
| 启动不连接 | 第一次真的要调工具时才连 |
| 连不上只降级 | `log.warn` + 返回空列表，本次对话继续用本地工具 |
| 失败后冷却 60 秒 | 避免 server 挂掉后每个请求都卡满 5 秒 |
| 握手/请求限时 | 各 5 秒，防止坏 server 拖死对话 |

**工具合并规则**（`AiToolRegistry`）：

| 场景 | 行为 |
|---|---|
| 本地 + MCP 不同名 | 本地在前，MCP 追加 |
| 同名 | 本地优先，MCP 侧改名 `mcp_原名`，并打 warn（不静默覆盖） |
| 总数 > 20 | 按「本地 → MCP」顺序截断并告警 |
| MCP 工具执行抛异常 | 转成「工具 X 执行失败：…」文本返回，不冲出循环 |

**实测**（DeepSeek + 本地 demo server）：

| 场景 | 结果 |
|---|---|
| MCP 开启，调用 `shopPitch` | 4.2s，3 步，回复用了外部工具的结果 |
| MCP 开启但 server 启动失败 | HTTP 200，正常回答，模型说明「没有这个工具」，7s（含 5s 连接超时） |
| MCP 关闭（默认） | 工具列表仍为本地 3 个，启动无 MCP 日志 |

**已知粗糙点**：MCP 工具返回的内容是 SDK 的 JSON 结构（形如 `[{"text":"…"}]`），
模型能读懂，但直接展示不好看；后续可以加一层文本抽取。

---
## 4. 代码结构

```
com.xiangli.modules.ai
├── AiProperties        # xiangli.ai.* 配置，usable() 判断是否具备真实调用能力
├── AiClient            # 基于 Spring AI ChatClient，只负责取 content
├── AiException         # 带 code 的异常（MISSING_KEY / NO_MODEL / HTTP_ERROR / BAD_RESPONSE）
├── AiHealthIndicator   # /actuator/health 里的 ai 组件（不调用模型，只报配置形态）
├── AiBulkhead          # 舱壁：限制同时调用模型的请求数，满则快速降级
├── embedding/
│   ├── EmbeddingProperties      # xiangli.ai.embedding.*
│   ├── EmbeddingConfig          # 条件装配 embedding 模型 + SimpleVectorStore
│   ├── ShopVectorIndexer        # 重建调度、语义检索和超时降级
│   └── ShopIndexWriter          # 增量写入、下架清理和索引持久化
├── mcp/
│   ├── McpClientProperties     # xiangli.ai.mcp.* 配置
│   ├── McpToolProvider         # 懒连接 + 失败降级 + 冷却
│   └── McpToolCallbackAdapter  # 改名 + 异常转文本
├── context/                    # TokenEstimator 与 HistoryCompactor
├── memory/
│   ├── AiChatMemory            # 会话记忆门面：只存一问一答、清洗、窗口截断
│   ├── LruChatMemoryRepository # 有容量上限的存储（access-order LRU）
│   └── AiMemoryConfig          # 装配原文和摘要共用的 LRU 存储
├── agent/
│   ├── AgentLoopFlow   # 单 Agent 执行体：拼消息 → 带工具调一次模型 → 取最终文本
│   ├── TracedToolCallingManager # 框架 ToolCallingManager 装饰器：轨迹 + 次数上限
│   ├── AgentTrace      # 请求级轨迹（steps / 工具计数 / 店铺收集器）
│   ├── AiToolCallingConfig # 注册上面的 manager（覆盖框架默认实现）
│   ├── AiToolBox       # 只读工具：searchShop / shopDetail / hotBlogs
│   ├── PlainTextToolResultConverter # 工具结果透传，避免多一层引号
│   └── FlowResult      # 回答 + 轨迹 + 触达店铺 + 工具调用次数
└── dto/
    ├── BlogDraftRequest / BlogDraft
    ├── ShopAiSummary
    └── ChatMessage / ChatRequest / ChatReply / ChatLink

com.xiangli.modules.ai.service
├── IAiService
└── impl/AiServiceImpl  # 薄门面：5 个方法全部委托

com.xiangli.modules.ai.chat
├── AiChatOrchestrator  # 准备上下文、执行 Agent、组装回复
├── AiConversationSupport # 历史清洗 + 会话记忆读取
├── AiReplyAssembler    # 链接与 sources 组装
└── AiRoute             # 事后标签：SIMPLE / AGENT

com.xiangli.modules.ai.shop
└── ShopSearchQuery     # 排除压测店铺，统一区域筛选和评分排序

com.xiangli.modules.ai.retrieval
└── AiRetrievalService  # 区域和品类提取、关键词查询、品类兜底、语义补位

com.xiangli.modules.ai.prompt
└── AiPromptFactory     # prompt 文本、score10、draft/summary 提示词

com.xiangli.modules.ai.draft / summary
├── AiDraftService      # 草稿生成与解析
├── AiSummaryService    # 评价摘要与缓存
└── BlogDraftOutput / ShopAiSummaryOutput # Spring AI Structured Output 响应类型

com.xiangli.modules.ai.controller.AiController
```

和 `AmapPlaceClient` 的分工保持一致：**Client 只管发请求，重试/降级/缓存由 Service 决定**。

### 4.1 为什么用 Spring AI，以及升级代价

最初是手写的 `RestClient` + OpenAI 兼容协议，只依赖 `spring-boot-starter-web`；
后来换成了 Spring AI 的 `ChatClient`：

```java
String content = chatClient.prompt()
        .messages(promptMessages)   // SystemMessage / UserMessage / AssistantMessage
        .call()
        .content();
```

`AiClient` 的对外方法签名没变（`chat` / `chatMessages`），所以 `AiServiceImpl` 一行都没改——
这就是当初把模型调用收敛在一层里的价值。

**代价是要动底座**：

| 组件 | 迁移前 | 迁移后 | 说明 |
|---|---|---|---|
| Spring Boot | 3.2.5 | **3.5.16** | Spring AI 1.1.x 要求 Boot 3.5 |
| Spring AI | — | **1.1.8** | `spring-ai-starter-model-openai` + BOM |
| MyBatis-Plus | 3.5.5 | **3.5.8** | 3.5.9+ 把 `IService`/`ServiceImpl` 挪到了 `mybatis-plus-spring` 包下，要改二十几个 import；3.5.8 是最后一个「包路径不变」的版本 |

配置也从 `xiangli.ai.*` 多了一份 `spring.ai.openai.*`（key、base-url、model 在这里），
两个都指向同一个环境变量；改模型请用 `XIANGLI_AI_MODEL`（两处 yaml 已共用它，避免 capability 与实际请求模型不一致）：

```yaml
spring:
  ai:
    openai:
      api-key: ${DEEPSEEK_API_KEY:sk-not-configured}   # 占位值只为让自动配置能启动
      base-url: https://api.deepseek.com
      chat:
        options: { model: ${XIANGLI_AI_MODEL:deepseek-chat}, temperature: 0.7 }
```

> 占位 key 不会被发出去：业务层先用 `AiProperties.usable()` 判断，没配 Key 直接走兜底。

---

## 5. 前端入口

| 位置 | 交互 |
|---|---|
| **右下角悬浮球「AI」** | 点开后是小窗聊天面板，可连续提问 |
| 写笔记页 `#/blog/new/{shopId}` | 「AI 关键词」输入框 + 「AI 帮我写」按钮，生成后填入标题/正文，可继续修改 |
| 店铺详情页 | 「AI 点评摘要」卡片，点「生成」才请求（懒加载），避免每次进店都打模型 |

全部**按需触发**，不是自动调用——自动调用会让每次页面浏览都产生一次模型费用。

### 5.1 助手小窗

```
右下角悬浮球 (52×52)
  └─ 点击 → 320×420 面板
       ├─ 头部：巷里助手 + 状态徽标（在线 / 演示）+ 收起
       ├─ 消息区：用户消息右对齐橙色气泡，助手左对齐白色气泡
       └─ 输入框 + 发送（Enter 发送，Shift+Enter 换行）
```

实现要点：

- **纯 DOM 追加**，不依赖框架：`initAiWidget()` 在启动时创建悬浮球和面板，路由切换不会重建；
- **对话历史在内存里**（`aiHistory`），最多保留 200 条，回放最近 40 条（含当前问题）；
- **自动带上下文**：`aiCurrentShopId()` 从 `location.hash` 解析 `#/shop/{id}`，在店铺页提问时后端会把店铺名/人均/营业时间拼进 system prompt；
- **状态徽标**：`GET /ai/status` 只告诉你「在线 / 演示」，拿不到任何凭据；
- **失败不白屏**：请求异常时气泡里显示错误文本，按钮恢复可用。

样式在 `css/style.css` 的「AI 助手小窗」段，移动端媒体查询下面板变为左右各留 12px、高度 62vh。

---

## 6. 边界与未做

| 项 | 现状 | 说明 |
|---|---|---|
| 防刷 | 未做 | 生产应加「每用户每分钟 N 次」的 Redis 计数限流，否则会被刷爆额度 |
| 流式输出 | 未做 | 现在等完整响应；体验上流式更好，但要改 SSE |
| 提示词注入 | 部分防护 | 用户关键词直接拼进 prompt，生产应做长度/字符过滤 |
| 结果审核 | 未做 | 生成内容直接填进表单，用户可改；如果要自动发布必须过内容审核 |
| 多轮对话 | ✅ 已支持 | 后端按 token 预算保留完整轮次，开启服务端记忆后可压缩早期历史 |

---

## 7. 验证

```powershell
# 1. 无 Key 时的降级（应返回 fallback=true）
curl -X POST http://127.0.0.1:8082/ai/blog/draft `
  -H "Content-Type: application/json" `
  -d '{"shopId":1,"keywords":"适合带娃"}'

curl http://127.0.0.1:8082/ai/shop/1/summary
curl http://127.0.0.1:8082/ai/status

# 2. 对话（同样在演示模式下返回指路话术）
curl -X POST http://127.0.0.1:8082/ai/chat `
  -H "Content-Type: application/json" `
  -d '{"messages":[{"role":"user","content":"这家店人均多少？"}],"shopId":1}'

# 3. 配上 Key 后重启，同样请求 fallback 应为 false，reply 由模型生成
$env:XIANGLI_AI_KEY = 'sk-xxxx'
mvn spring-boot:run

# 4. 缓存生效：第二次请求 cached=true（仅真实生成的结果会被缓存）
curl "http://127.0.0.1:8082/ai/shop/1/summary?refresh=true"
curl "http://127.0.0.1:8082/ai/shop/1/summary"
```

> 端口用 8082：本机 8081 被 Docker/WSL 的 Keycloak 占用。

---

## 8. 面试怎么讲

> “AI 功能本身不难，难的是怎么让它不拖累主链路。
>
> 我把它当外部依赖处理：没配 Key、超时、模型返回格式不对，全部降级成模板或统计结果，
> 用 `fallback` 字段告诉前端，页面永远有内容。摘要结果按店缓存 6 小时，但只缓存成功结果——
> 否则一次故障会把错误内容固化。上下文也只喂 30 条评价、每条截断 120 字，控制成本和延迟。
>
> 还有一个细节：前端是点击才调用，不是进页面就调，不然每次浏览都是一次模型费用。
>
> 助手小窗是最能体现设计取舍的地方：它是一个覆盖在页面上的独立组件，路由切换不重建；
> 对话历史按 token 预算裁剪，默认保护最近 4 轮；在店铺页提问会自动把店铺上下文拼进 system prompt，
> 所以用户不用重复说‘我在看哪家店’。”
