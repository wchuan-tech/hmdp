package com.xiangli.evaluation;

import com.xiangli.modules.ai.embedding.ShopVectorIndexer;
import com.xiangli.modules.ai.retrieval.AiRetrievalService;
import com.xiangli.modules.shop.entity.Shop;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 离线评估执行器：读取数据集 → 逐配置执行（检索 → 候选回答 → 裁判评分）→ 聚合指标。
 * <p>
 * 并发与容错：
 * <ul>
 *   <li>每个配置用有界线程池（{@code eval.concurrency}，默认 3）跑用例；</li>
 *   <li>单条用例 30s 超时（{@code eval.case-timeout-ms}）；</li>
 *   <li>单条失败只记 {@code status=error} 与 {@code error_stage}，不中断整批。</li>
 * </ul>
 */
public class ModelEvaluationRunner {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final int REINDEX_LIMIT = 200;

    private final EvalConfig config;
    private final JsonlDatasetReader reader = new JsonlDatasetReader();
    private final AiRetrievalService aiRetrievalService;
    private final ShopVectorIndexer shopVectorIndexer;

    public ModelEvaluationRunner(EvalConfig config,
                                 AiRetrievalService aiRetrievalService,
                                 ShopVectorIndexer shopVectorIndexer) {
        this.config = config;
        this.aiRetrievalService = aiRetrievalService;
        this.shopVectorIndexer = shopVectorIndexer;
    }

    public EvalReport run() {
        List<EvalCase> cases = reader.read(config.getDataset());
        guardDataset(config.getDataset(), cases, config.isAllowFullDataset());
        if (config.getCandidates() == null || config.getCandidates().isEmpty()) {
            throw new IllegalStateException("eval.candidates 为空：至少要配置一个候选模型");
        }

        Map<String, Object> indexInfo = ensureIndex();
        EvalJudge judge = new EvalJudge(config.getJudge());
        judge.warmUp();

        // 先把所有模型预热好（含 embedding），再开始计时评估，避免冷加载把单条用例拖超时
        List<EvalConfig.Retrieval> retrievalCfgs = new ArrayList<>();
        List<EvalModelClient> candidateClients = new ArrayList<>();
        for (EvalConfig.Candidate candidate : config.getCandidates()) {
            retrievalCfgs.add(candidate.getRetrieval() == null
                    ? new EvalConfig.Retrieval() : candidate.getRetrieval());
            EvalModelClient client = new EvalModelClient(
                    candidate.getBaseUrl(), candidate.getApiKey(), candidate.getModel(),
                    candidate.getTemperature(), candidate.getTimeoutMs(), candidate.getMaxTokens(), null);
            client.warmUp();
            candidateClients.add(client);
        }
        warmEmbedding();

        List<EvalReport.ConfigReport> configReports = new ArrayList<>();
        for (int ci = 0; ci < config.getCandidates().size(); ci++) {
            EvalConfig.Candidate candidate = config.getCandidates().get(ci);
            EvalConfig.Retrieval retrievalCfg = retrievalCfgs.get(ci);
            EvalModelClient candidateClient = candidateClients.get(ci);
            List<EvalReport.CaseReport> caseReports = runConfig(retrievalCfg, candidateClient, judge, cases);
            EvalReport.Metrics metrics = aggregate(caseReports);

            String name = candidate.getName();
            if (name == null || name.isBlank()) {
                name = candidate.getModel() + "-" + retrievalCfg.getStrategy() + "-k" + retrievalCfg.getTopK();
            }
            configReports.add(new EvalReport.ConfigReport(
                    name,
                    new EvalReport.CandidateInfo(candidate.getModel(), candidate.getBaseUrl(), candidate.getTemperature()),
                    new EvalReport.RetrievalInfo(retrievalCfg.getStrategy(), retrievalCfg.getTopK()),
                    metrics,
                    caseReports));
        }

        EvalConfig.Judge judgeCfg = config.getJudge();
        EvalReport.RunInfo runInfo = new EvalReport.RunInfo(
                LocalDateTime.now().format(TS),
                config.getDataset(),
                cases.size(),
                new EvalReport.JudgeInfo(judgeCfg.getBaseUrl(), judgeCfg.getModel(),
                        judgeCfg.getTemperature(), judgeCfg.getResponseFormat()),
                config.getConcurrency(),
                config.getCaseTimeoutMs(),
                config.isAutoReindex(),
                indexInfo);
        return new EvalReport(runInfo, configReports);
    }

    /** 预热 bge-m3：Ollama 可能因为显存调度卸载过它，不预热的话第一条语义检索会超时被跳过 */
    private void warmEmbedding() {
        if (shopVectorIndexer == null) {
            return;
        }
        try {
            if (shopVectorIndexer.enabled()) {
                shopVectorIndexer.lookup("预热", 1);
            }
        } catch (Exception ignored) {
            // 预热失败由真实用例记录
        }
    }

    /** 默认只允许 5 条冒烟集；全量必须显式打开 allowFullDataset */
    private void guardDataset(String location, List<EvalCase> cases, boolean allowFull) {
        String lower = location == null ? "" : location.toLowerCase(Locale.ROOT);
        boolean isSmokeName = lower.endsWith("smoke-dataset.jsonl");
        if (!allowFull && (!isSmokeName || cases.size() > 5)) {
            throw new IllegalStateException(
                    "默认只允许跑 5 条冒烟集（smoke-dataset.jsonl）。"
                            + " 全量数据集需显式设置 eval.allow-full-dataset=true"
                            + "（-Deval.allow-full-dataset=true 或环境变量 EVAL_ALLOW_FULL_DATASET=true）");
        }
    }

    private Map<String, Object> ensureIndex() {
        if (!config.isAutoReindex()) {
            Map<String, Object> skipped = new LinkedHashMap<>();
            skipped.put("skipped", true);
            return skipped;
        }
        try {
            Map<String, Object> summary = shopVectorIndexer.reindex(REINDEX_LIMIT);
            Map<String, Object> copy = new LinkedHashMap<>();
            if (summary != null) {
                copy.putAll(summary);
            }
            return copy;
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("error", EvalModelClient.rootMessage(e));
            return error;
        }
    }

    private List<EvalReport.CaseReport> runConfig(EvalConfig.Retrieval retrievalCfg,
                                                  EvalModelClient candidateClient,
                                                  EvalJudge judge,
                                                  List<EvalCase> cases) {
        int concurrency = Math.max(1, config.getConcurrency());
        ExecutorService pool = Executors.newFixedThreadPool(concurrency, runnable -> {
            Thread thread = new Thread(runnable, "eval-batch");
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<Future<EvalReport.CaseReport>> futures = new ArrayList<>();
            for (EvalCase evalCase : cases) {
                futures.add(pool.submit(() -> runWithTimeout(evalCase, retrievalCfg, candidateClient, judge)));
            }
            List<EvalReport.CaseReport> reports = new ArrayList<>();
            for (int i = 0; i < futures.size(); i++) {
                EvalCase evalCase = cases.get(i);
                try {
                    reports.add(futures.get(i).get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    reports.add(errorReport(evalCase, "unknown", "评估线程被中断", 0L, null, null, null));
                } catch (Exception e) {
                    reports.add(errorReport(evalCase, "unknown", EvalModelClient.rootMessage(e), 0L, null, null, null));
                }
            }
            return reports;
        } finally {
            pool.shutdownNow();
        }
    }

    /** 给单条用例单独套一层 30s 超时：超时后取消子任务并记为 timeout 错误 */
    private EvalReport.CaseReport runWithTimeout(EvalCase evalCase,
                                                 EvalConfig.Retrieval retrievalCfg,
                                                 EvalModelClient candidateClient,
                                                 EvalJudge judge) {
        ExecutorService single = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "eval-case-" + evalCase.id());
            thread.setDaemon(true);
            return thread;
        });
        try {
            Future<EvalReport.CaseReport> future = single.submit(
                    () -> evaluateOne(evalCase, retrievalCfg, candidateClient, judge));
            try {
                return future.get(config.getCaseTimeoutMs(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                return errorReport(evalCase, "timeout",
                        "用例执行超过 " + config.getCaseTimeoutMs() + "ms",
                        config.getCaseTimeoutMs(), null, null, null);
            } catch (ExecutionException e) {
                return errorReport(evalCase, "unknown", EvalModelClient.rootMessage(e.getCause()),
                        0L, null, null, null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                future.cancel(true);
                return errorReport(evalCase, "unknown", "评估被中断", 0L, null, null, null);
            }
        } finally {
            single.shutdownNow();
        }
    }

    private EvalReport.CaseReport evaluateOne(EvalCase evalCase,
                                              EvalConfig.Retrieval retrievalCfg,
                                              EvalModelClient candidateClient,
                                              EvalJudge judge) {
        long startNs = System.nanoTime();
        int topK = Math.max(1, retrievalCfg.getTopK());

        List<Shop> shops = List.of();
        List<String> retrievedDocIds = null;
        Double recall = null;
        Double mrr = null;
        String answer = null;
        Integer answerIn = null;
        Integer answerOut = null;
        boolean estimated = false;
        EvalJudge.JudgeResult judgeResult = null;
        String errorStage = null;
        String errorMessage = null;

        try {
            shops = new EvalRetrieval(aiRetrievalService, shopVectorIndexer).retrieve(retrievalCfg, evalCase.query());
            retrievedDocIds = shops.stream().map(shop -> "shop-" + shop.getId()).toList();
            recall = EvalMetrics.recallAtK(retrievedDocIds, evalCase.expectedDocIds(), topK);
            mrr = EvalMetrics.reciprocalRank(retrievedDocIds, evalCase.expectedDocIds(), topK);
        } catch (Exception e) {
            errorStage = "retrieval";
            errorMessage = EvalModelClient.rootMessage(e);
        }

        if (errorStage == null) {
            try {
                ChatCallResult call = candidateClient.chat(EvalPrompts.candidateSystem(),
                        EvalPrompts.candidateUser(evalCase.query(), shops));
                answer = call.text();
                answerIn = call.inputTokens();
                answerOut = call.outputTokens();
                estimated = call.tokensEstimated();
            } catch (Exception e) {
                errorStage = "generation";
                errorMessage = EvalModelClient.rootMessage(e);
            }
        }

        if (errorStage == null) {
            try {
                judgeResult = judge.judge(evalCase, shops, answer);
            } catch (Exception e) {
                errorStage = "judge";
                errorMessage = EvalModelClient.rootMessage(e);
            }
        }

        long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
        Integer judgeIn = judgeResult == null ? null : judgeResult.inputTokens();
        Integer judgeOut = judgeResult == null ? null : judgeResult.outputTokens();
        boolean estimatedTotal = estimated || (judgeResult != null && judgeResult.tokensEstimated());
        Integer totalIn = sumTokens(answerIn, judgeIn);
        Integer totalOut = sumTokens(answerOut, judgeOut);

        EvalReport.TokenUsageReport tokenUsage = new EvalReport.TokenUsageReport(
                answerIn, answerOut, judgeIn, judgeOut, totalIn, totalOut, estimatedTotal);
        EvalReport.JudgeReport judgeReport = judgeResult == null ? null
                : new EvalReport.JudgeReport(judgeResult.faithfulness(), judgeResult.relevance(), judgeResult.reason());

        return new EvalReport.CaseReport(
                evalCase.id(), evalCase.query(), evalCase.expectedDocIds(), retrievedDocIds,
                recall, mrr, answer, judgeReport, latencyMs, tokenUsage,
                errorStage == null ? "ok" : "error", errorStage, errorMessage);
    }

    private static Integer sumTokens(Integer a, Integer b) {
        if (a == null && b == null) {
            return null;
        }
        return (a == null ? 0 : a) + (b == null ? 0 : b);
    }

    private EvalReport.CaseReport errorReport(EvalCase evalCase, String stage, String message,
                                              long latencyMs, List<String> retrievedDocIds,
                                              Double recall, Double mrr) {
        return new EvalReport.CaseReport(
                evalCase.id(), evalCase.query(), evalCase.expectedDocIds(), retrievedDocIds,
                recall, mrr, null, null, latencyMs,
                new EvalReport.TokenUsageReport(null, null, null, null, null, null, false),
                "error", stage, message);
    }

    private EvalReport.Metrics aggregate(List<EvalReport.CaseReport> reports) {
        List<Double> recalls = reports.stream().map(EvalReport.CaseReport::recallAtK)
                .filter(Objects::nonNull).toList();
        List<Double> mrrs = reports.stream().map(EvalReport.CaseReport::mrr)
                .filter(Objects::nonNull).toList();
        List<Double> faithfulness = reports.stream()
                .filter(r -> r.judge() != null && r.judge().faithfulness() != null)
                .map(r -> (double) r.judge().faithfulness()).toList();
        List<Double> relevance = reports.stream()
                .filter(r -> r.judge() != null && r.judge().relevance() != null)
                .map(r -> (double) r.judge().relevance()).toList();
        List<Long> latencies = reports.stream().map(EvalReport.CaseReport::latencyMs)
                .filter(Objects::nonNull).sorted().toList();

        EvalReport.LatencyStats latencyStats = latencies.isEmpty()
                ? new EvalReport.LatencyStats(null, null, null)
                : new EvalReport.LatencyStats(avgLong(latencies), percentile(latencies, 0.50), percentile(latencies, 0.95));

        long inputSum = 0;
        long outputSum = 0;
        int estimatedCases = 0;
        for (EvalReport.CaseReport report : reports) {
            EvalReport.TokenUsageReport usage = report.tokenUsage();
            if (usage == null) {
                continue;
            }
            if (usage.totalInputTokens() != null) {
                inputSum += usage.totalInputTokens();
            }
            if (usage.totalOutputTokens() != null) {
                outputSum += usage.totalOutputTokens();
            }
            if (usage.estimated()) {
                estimatedCases++;
            }
        }

        int ok = (int) reports.stream().filter(r -> "ok".equals(r.status())).count();
        int error = reports.size() - ok;
        return new EvalReport.Metrics(
                mean(recalls), mean(mrrs), mean(faithfulness), mean(relevance),
                latencyStats, new EvalReport.TokenTotals(inputSum, outputSum, estimatedCases),
                reports.size(), ok, error);
    }

    private static Double mean(List<Double> values) {
        if (values.isEmpty()) {
            return null;
        }
        double sum = 0;
        for (Double value : values) {
            sum += value;
        }
        return sum / values.size();
    }

    private static long avgLong(List<Long> values) {
        long sum = 0;
        for (Long value : values) {
            sum += value;
        }
        return Math.round(sum / (double) values.size());
    }

    private static long percentile(List<Long> sorted, double p) {
        int n = sorted.size();
        int idx = (int) Math.ceil(p * n) - 1;
        idx = Math.max(0, Math.min(n - 1, idx));
        return sorted.get(idx);
    }
}
