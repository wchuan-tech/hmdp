package com.xiangli.evaluation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;

/**
 * 把一次评估结果写成 {@code <output-dir>/<timestamp>/report.json} 与 {@code summary.md}。
 * report.json 使用 snake_case，不含任何 api-key。
 */
public class EvalReportWriter {

    private final ObjectMapper mapper = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .enable(SerializationFeature.INDENT_OUTPUT);

    public Path write(EvalReport report, String outputDir) throws IOException {
        String root = (outputDir == null || outputDir.isBlank()) ? "target/eval-reports" : outputDir;
        Path dir = Paths.get(root).resolve(report.run().timestamp());
        Files.createDirectories(dir);
        mapper.writeValue(dir.resolve("report.json").toFile(), report);
        Files.writeString(dir.resolve("summary.md"), summary(report), StandardCharsets.UTF_8);
        return dir;
    }

    private String summary(EvalReport report) {
        EvalReport.RunInfo run = report.run();
        StringBuilder sb = new StringBuilder();
        sb.append("# 模型评估汇总\n\n");
        sb.append("- 运行时间：").append(run.timestamp()).append("\n");
        sb.append("- 数据集：").append(run.dataset()).append("（").append(run.datasetSize()).append(" 条）\n");
        sb.append("- 裁判模型：").append(run.judge().model()).append(" @ ").append(run.judge().baseUrl())
                .append("（temperature=").append(run.judge().temperature())
                .append("，response-format=").append(run.judge().responseFormat()).append("）\n");
        sb.append("- 并发：").append(run.concurrency())
                .append("，单条超时：").append(run.caseTimeoutMs()).append(" ms\n");
        sb.append("- 向量索引：").append(run.indexInfo() == null ? "未执行" : run.indexInfo()).append("\n\n");

        sb.append("| 配置 | 候选模型 | 检索 | Recall@K | MRR | Faithfulness | Relevance | 平均延迟(ms) | P95(ms) | 输入Token | 输出Token | 成功/错误 |\n");
        sb.append("|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n");
        for (EvalReport.ConfigReport c : report.configs()) {
            EvalReport.Metrics m = c.metrics();
            sb.append("| ").append(escape(c.name()))
                    .append(" | ").append(escape(c.candidate().model()))
                    .append(" | ").append(escape(c.retrieval().strategy())).append("(k=").append(c.retrieval().topK()).append(")")
                    .append(" | ").append(fmt(m.recallAtK()))
                    .append(" | ").append(fmt(m.mrr()))
                    .append(" | ").append(fmt(m.faithfulnessAvg()))
                    .append(" | ").append(fmt(m.relevanceAvg()))
                    .append(" | ").append(latency(m.latencyMs() == null ? null : m.latencyMs().avg()))
                    .append(" | ").append(latency(m.latencyMs() == null ? null : m.latencyMs().p95()))
                    .append(" | ").append(m.tokenUsage().inputTokens())
                    .append(" | ").append(m.tokenUsage().outputTokens())
                    .append(" | ").append(m.okCases()).append("/").append(m.errorCases())
                    .append(" |\n");
        }
        sb.append('\n');

        sb.append("> 指标说明：Recall@K = 前 K 个检索结果命中标准答案的比例；MRR = 首个相关文档倒数排名的均值；")
                .append("Faithfulness / Relevance 为裁判 1-5 分均值；延迟为单条用例端到端耗时（检索 + 候选回答 + 裁判评分）。\n");
        sb.append("> Token 数优先取模型响应 usage，缺失时为估算值（report.json 中 token_usage.estimated=true）。\n\n");

        boolean anyError = report.configs().stream()
                .flatMap(c -> c.cases().stream())
                .anyMatch(c -> !"ok".equals(c.status()));
        if (anyError) {
            sb.append("## 错误用例\n\n");
            sb.append("| 配置 | 用例 | 阶段 | 错误 |\n");
            sb.append("|---|---|---|---|\n");
            for (EvalReport.ConfigReport c : report.configs()) {
                for (EvalReport.CaseReport caseReport : c.cases()) {
                    if ("ok".equals(caseReport.status())) {
                        continue;
                    }
                    sb.append("| ").append(escape(c.name()))
                            .append(" | ").append(escape(caseReport.id()))
                            .append(" | ").append(escape(caseReport.errorStage()))
                            .append(" | ").append(escape(caseReport.errorMessage()))
                            .append(" |\n");
                }
            }
            sb.append('\n');
        }

        sb.append("## 配置明细\n\n");
        for (EvalReport.ConfigReport c : report.configs()) {
            sb.append("- ").append(escape(c.name())).append("：模型 ").append(escape(c.candidate().model()))
                    .append("，base-url ").append(escape(c.candidate().baseUrl()))
                    .append("，检索 ").append(escape(c.retrieval().strategy()))
                    .append("（top-k=").append(c.retrieval().topK()).append("）\n");
        }
        return sb.toString();
    }

    private static String fmt(Double value) {
        return value == null ? "—" : String.format(Locale.ROOT, "%.4f", value);
    }

    private static String latency(Long value) {
        return value == null ? "—" : String.valueOf(value);
    }

    private static String escape(String text) {
        return text == null ? "" : text.replace("|", "\\|").replace("\n", " ");
    }
}
