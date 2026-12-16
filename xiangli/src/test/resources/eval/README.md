# model-evaluation（离线评估模块）

独立于业务代码的**模型与检索离线评估**：对多组「候选模型 + 检索策略」自动跑 Golden Dataset，
输出可复现的 JSON 明细报告与 Markdown 横向对比表。

## 1. 目录与组成

```
src/test/java/com/xiangli/evaluation/
├── EvalConfig.java             # eval.* 配置（Binder 绑定 application-eval.yml）
├── EvalCase.java               # 单条用例
├── JsonlDatasetReader.java     # 读 JSONL + 字段校验
├── EvalMetrics.java            # Recall@K / MRR（纯代码计算）
├── EvalRetrieval.java          # 复用现有 RAG：hybrid / semantic
├── EvalPrompts.java            # 候选回答与裁判评分的提示词
├── EvalModelClient.java        # 独立 OpenAI 兼容客户端（每配置一份 base-url/key/model）
├── EvalJudge.java              # LLM-as-a-Judge：temperature=0 + 强制 JSON Schema/ResponseFormat
├── EvalReport.java             # 报告数据结构
├── ModelEvaluationRunner.java  # 有界线程池、30s 超时、错误隔离、聚合
├── EvalReportWriter.java       # report.json + summary.md
├── ModelEvaluationSmokeTest.java   # 冒烟入口（默认 5 条）
├── EvalMetricsTest.java        # 指标纯单测
└── EvalDatasetGuardTest.java   # 数据集读取 + 全量成本保护单测

src/test/resources/application-eval.yml      # 评估配置（env 覆盖）
src/test/resources/eval/smoke-dataset.jsonl  # 5 条冒烟集（默认）
src/test/resources/eval/dataset.jsonl        # 12 条全量集（默认禁止）
```

不修改任何核心业务代码（Controller / Service / Entity），不新增依赖，不改 pom。

## 2. 快速运行

前置：本地 MySQL（`xiangli` 库）、Redis、Ollama（`bge-m3` 向量模型 + `qwen2.5:3b` 对话模型）。
（`tools/start-ollama.ps1` 会起 Ollama 并预热 bge-m3；首次需要 `ollama pull --insecure qwen2.5:3b`。）

```powershell
cd xiangli

# 默认：只跑 5 条冒烟集
mvn test -Dtest=ModelEvaluationSmokeTest

# 指标/数据集纯单测（不调模型）
mvn test -Dtest=EvalMetricsTest,EvalDatasetGuardTest

# 全量（必须先明确确认成本）
mvn test -Dtest=ModelEvaluationSmokeTest `
  -Deval.dataset=classpath:eval/dataset.jsonl -Deval.allow-full-dataset=true
```

产物：`target/eval-reports/<yyyyMMdd-HHmmss>/report.json` + `summary.md`
（目录在 `target/` 下，已 gitignore）。

## 3. 数据集格式（JSONL）

每行一个 JSON 对象：

```json
{"id":"smoke-01","query":"临桂区评分最高的KTV是哪家","expected_doc_ids":["shop-9","shop-12"],"reference_answer":"..."}
```

- `id` 唯一；`query` 用户问题；`expected_doc_ids` 标准答案文档 ID（`shop-{shopId}`，也接受纯数字）；
- `reference_answer` 给裁判做相关性参考；
- 默认**只允许** `smoke-dataset.jsonl` 且 ≤5 条；跑 `dataset.jsonl` 必须显式打开 `eval.allow-full-dataset`。

## 4. 配置（`application-eval.yml`，全部支持环境变量覆盖）

| 配置 | 默认 | 环境变量 |
|---|---|---|
| 数据集 | `classpath:eval/smoke-dataset.jsonl` | `EVAL_DATASET` |
| 允许全量 | `false` | `EVAL_ALLOW_FULL_DATASET` |
| 并发 | `3` | `EVAL_CONCURRENCY` |
| 单条超时 | `30000` ms | `EVAL_CASE_TIMEOUT_MS` |
| 输出目录 | `target/eval-reports` | `EVAL_OUTPUT_DIR` |
| 评估前自动补建向量索引 | `true` | `EVAL_AUTO_REINDEX` |
| 裁判 base-url / key / model | 本地 Ollama / `ollama` / `qwen2.5:3b` | `EVAL_JUDGE_BASE_URL` / `EVAL_JUDGE_API_KEY` / `EVAL_JUDGE_MODEL` |
| 裁判温度 | `0.0`（固定） | — |
| 裁判结构化输出 | `json_schema` | `EVAL_JUDGE_RESPONSE_FORMAT`（`json_schema` / `json_object`） |
| 候选 1（hybrid, top-k=5） | 本地 Ollama / `qwen2.5:3b` | `EVAL_CANDIDATE_BASE_URL` / `EVAL_CANDIDATE_API_KEY` / `EVAL_CANDIDATE_MODEL` |
| 候选 2（semantic, top-k=5） | 本地 Ollama / `qwen2.5:3b` | `EVAL_CANDIDATE2_BASE_URL` / `EVAL_CANDIDATE2_API_KEY` / `EVAL_CANDIDATE2_MODEL` |
| embedding（复用现有） | `bge-m3` @ `http://127.0.0.1:11434` | `EMBEDDING_BASE_URL` / `EMBEDDING_MODEL` / `EMBEDDING_API_KEY` |

切到任意 OpenAI 兼容接口（示例：DeepSeek）：

```powershell
$env:EVAL_JUDGE_BASE_URL='https://api.deepseek.com'
$env:EVAL_JUDGE_API_KEY=$env:DEEPSEEK_API_KEY
$env:EVAL_JUDGE_MODEL='deepseek-chat'
$env:EVAL_JUDGE_RESPONSE_FORMAT='json_object'
$env:EVAL_CANDIDATE_BASE_URL='https://api.deepseek.com'
$env:EVAL_CANDIDATE_API_KEY=$env:DEEPSEEK_API_KEY
$env:EVAL_CANDIDATE_MODEL='deepseek-chat'
$env:EVAL_CANDIDATE2_BASE_URL='https://api.deepseek.com'
$env:EVAL_CANDIDATE2_API_KEY=$env:DEEPSEEK_API_KEY
$env:EVAL_CANDIDATE2_MODEL='deepseek-chat'
mvn test -Dtest=ModelEvaluationSmokeTest
```

api-key 只进内存，不写进 `report.json` / `summary.md`。

## 5. 指标口径

- **检索层（确定性）**：`Recall@K = 前 K 个检索结果 ∩ 标准答案 / |标准答案|`；`MRR = 首个相关文档的 1/rank`（无命中 0）。
  K 取该配置的 `retrieval.top-k`。
- **生成层（LLM 裁判）**：`faithfulness`（回答事实是否有检索资料支撑）、`relevance`（是否切题并覆盖参考答案），
  1-5 整数；`reason` 为短扣分原因。`temperature=0.0`，`response_format` 强制结构化输出；解析后校验必填字段与范围。
- **性能**：每条用例 `latency_ms` 为端到端耗时（检索 + 候选回答 + 裁判评分）；`token_usage` 记录候选/裁判各自的
  输入输出 token（模型响应缺 usage 时用估算并置 `estimated=true`）。
- 单条异常/超时（30s）只记 `status=error` + `error_stage`（`retrieval` / `generation` / `judge` / `timeout`），
  不中断整批；聚合时错误计入 `error_cases`，成功用例参与均值。

## 6. 实现要点与已知边界

- 候选/裁判**各自独立构造** `OpenAiApi + OpenAiChatModel`（按配置的 base-url/key/model），
  不复用生产 `AiClient`，避免候选模型之间/与裁判互相污染。
- 检索复用现有 `AiRetrievalService#retrieve`（hybrid）与 `ShopVectorIndexer#lookup`（semantic），
  **不改核心检索代码**；因此 semantic 的相似度阈值固定 0.45、hybrid 上限固定 5 家。
- 模型不可达（连接失败）时冒烟测试自动跳过（Assumptions），避免无本地模型的 CI 变红；
  若模型可达但返回不合 schema，则按用例错误暴露出来。
- 评估开始前会预热裁判/候选/embedding 模型（Ollama 冷加载可能十几秒），避免第一条用例被 30s 超时误杀；
  预热调用不计入用例 token。
- `application-eval.yml` 里 embedding `timeout-millis` 调成 15s（仅评估 profile），
  因为 Ollama 可能卸载过 bge-m3，首次语义检索需要重新加载。
- 向量索引来自 `data/vector/`（由现有 `POST /ai/admin/reindex` 或 `eval.auto-reindex` 构建）；
  若首次在干净环境跑且开启 auto-reindex，会自动补建 60 家店的索引（约 6s）。
