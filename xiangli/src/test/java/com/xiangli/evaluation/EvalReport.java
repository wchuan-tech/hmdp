package com.xiangli.evaluation;

import java.util.List;
import java.util.Map;

/**
 * 一次评估运行的完整报告（写入 report.json）。
 * 序列化时统一转成 snake_case（见 EvalReportWriter）。
 */
public record EvalReport(RunInfo run, List<ConfigReport> configs) {

    public record RunInfo(String timestamp,
                          String dataset,
                          int datasetSize,
                          JudgeInfo judge,
                          int concurrency,
                          long caseTimeoutMs,
                          boolean autoReindex,
                          Map<String, Object> indexInfo) {
    }

    /** 裁判配置摘要（不含 api-key） */
    public record JudgeInfo(String baseUrl, String model, double temperature, String responseFormat) {
    }

    public record ConfigReport(String name,
                               CandidateInfo candidate,
                               RetrievalInfo retrieval,
                               Metrics metrics,
                               List<CaseReport> cases) {
    }

    /** 候选模型摘要（不含 api-key） */
    public record CandidateInfo(String model, String baseUrl, double temperature) {
    }

    public record RetrievalInfo(String strategy, int topK) {
    }

    public record Metrics(Double recallAtK,
                          Double mrr,
                          Double faithfulnessAvg,
                          Double relevanceAvg,
                          LatencyStats latencyMs,
                          TokenTotals tokenUsage,
                          int totalCases,
                          int okCases,
                          int errorCases) {
    }

    public record LatencyStats(Long avg, Long p50, Long p95) {
    }

    public record TokenTotals(long inputTokens, long outputTokens, int estimatedCases) {
    }

    public record CaseReport(String id,
                             String query,
                             List<String> expectedDocIds,
                             List<String> retrievedDocIds,
                             Double recallAtK,
                             Double mrr,
                             String answer,
                             JudgeReport judge,
                             Long latencyMs,
                             TokenUsageReport tokenUsage,
                             String status,
                             String errorStage,
                             String errorMessage) {
    }

    public record JudgeReport(Integer faithfulness, Integer relevance, String reason) {
    }

    /** 单条用例的 token 明细：候选回答 + 裁判两次调用分别记录，并给出合计 */
    public record TokenUsageReport(Integer answerInputTokens,
                                   Integer answerOutputTokens,
                                   Integer judgeInputTokens,
                                   Integer judgeOutputTokens,
                                   Integer totalInputTokens,
                                   Integer totalOutputTokens,
                                   boolean estimated) {
    }
}
