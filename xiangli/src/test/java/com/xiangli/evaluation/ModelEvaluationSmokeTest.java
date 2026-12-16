package com.xiangli.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiangli.modules.ai.embedding.ShopVectorIndexer;
import com.xiangli.modules.ai.retrieval.AiRetrievalService;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 冒烟评估：默认只跑 {@code smoke-dataset.jsonl}（5 条）。
 * <p>
 * 需要本机 MySQL / Redis / Ollama（bge-m3 + qwen2.5:3b）或对应环境变量；
 * 模型服务不可达时测试自动跳过（Assumptions），不会让 CI 变红。
 * 全量 {@code dataset.jsonl} 需显式 {@code -Deval.dataset=classpath:eval/dataset.jsonl -Deval.allow-full-dataset=true}。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("eval")
class ModelEvaluationSmokeTest {

    @Resource
    private Environment environment;

    @Resource
    private AiRetrievalService aiRetrievalService;

    @Resource
    private ShopVectorIndexer shopVectorIndexer;

    @Test
    void smoke_evaluation_generates_report_and_summary() throws Exception {
        EvalConfig config = Binder.get(environment)
                .bind("eval", Bindable.of(EvalConfig.class))
                .orElseThrow(() -> new IllegalStateException("缺少 eval 配置（application-eval.yml）"));
        assumeModelsReachable(config);

        ModelEvaluationRunner runner = new ModelEvaluationRunner(config, aiRetrievalService, shopVectorIndexer);
        EvalReport report = runner.run();
        Path dir = new EvalReportWriter().write(report, config.getOutputDir());

        Path reportFile = dir.resolve("report.json");
        Path summaryFile = dir.resolve("summary.md");
        assertTrue(Files.isRegularFile(reportFile), "report.json 应生成");
        assertTrue(Files.isRegularFile(summaryFile), "summary.md 应生成");

        JsonNode root = new ObjectMapper().readTree(Files.readString(reportFile, StandardCharsets.UTF_8));
        JsonNode run = root.path("run");
        assertEquals(5, run.path("dataset_size").asInt(), "默认应只跑 5 条冒烟集");
        assertEquals(0.0, run.path("judge").path("temperature").asDouble(), 1e-9, "裁判温度必须是 0");
        String judgeFormat = run.path("judge").path("response_format").asText();
        assertTrue("json_schema".equals(judgeFormat) || "json_object".equals(judgeFormat),
                "裁判必须使用结构化输出（json_schema / json_object），实际: " + judgeFormat);
        assertTrue(run.path("index_info").isObject(), "应记录向量索引状态");

        JsonNode configs = root.path("configs");
        assertEquals(config.getCandidates().size(), configs.size(), "每个候选配置都应产出结果");
        assertTrue(configs.size() >= 2, "至少应对比 2 组配置");
        for (JsonNode cfg : configs) {
            JsonNode metrics = cfg.path("metrics");
            assertTrue(metrics.path("recall_at_k").isNumber(), "应有 Recall@K");
            assertTrue(metrics.path("mrr").isNumber(), "应有 MRR");
            assertTrue(metrics.path("faithfulness_avg").isNumber(), "应有 faithfulness 均值");
            assertTrue(metrics.path("relevance_avg").isNumber(), "应有 relevance 均值");
            assertEquals(0, metrics.path("error_cases").asInt(),
                    "冒烟集不应有错误用例: " + cfg.path("name").asText());
            assertEquals(5, cfg.path("cases").size(), "每个配置跑 5 条用例");

            for (JsonNode c : cfg.path("cases")) {
                assertEquals("ok", c.path("status").asText(),
                        "用例失败: " + c.path("id").asText() + " -> " + c.path("error_message").asText());
                assertTrue(c.path("id").isTextual());
                assertTrue(c.path("expected_doc_ids").isArray());
                assertTrue(c.path("retrieved_doc_ids").isArray());
                assertTrue(c.path("latency_ms").isNumber());
                assertTrue(c.path("token_usage").isObject());
                assertTrue(c.path("token_usage").path("total_input_tokens").isNumber());
                assertTrue(c.path("token_usage").path("total_output_tokens").isNumber());

                JsonNode judge = c.path("judge");
                int faithfulness = judge.path("faithfulness").asInt();
                int relevance = judge.path("relevance").asInt();
                assertTrue(faithfulness >= 1 && faithfulness <= 5, "faithfulness 应在 1-5");
                assertTrue(relevance >= 1 && relevance <= 5, "relevance 应在 1-5");
                assertFalse(judge.path("reason").asText().isBlank(), "reason 不能为空");
            }
        }

        String summary = Files.readString(summaryFile, StandardCharsets.UTF_8);
        assertTrue(summary.contains("Recall@K"), "summary.md 应包含指标表头");
        assertTrue(summary.contains("MRR"));
        for (EvalConfig.Candidate candidate : config.getCandidates()) {
            assertTrue(summary.contains(candidate.getName()), "summary.md 应包含配置: " + candidate.getName());
        }

        System.out.println("[eval-smoke] report dir = " + dir.toAbsolutePath());
        System.out.println("[eval-smoke] summary = " + summaryFile.toAbsolutePath());
        for (JsonNode cfg : configs) {
            JsonNode m = cfg.path("metrics");
            System.out.printf("[eval-smoke] %s: recall@k=%.4f mrr=%.4f faithfulness=%.4f relevance=%.4f latency_avg=%s%n",
                    cfg.path("name").asText(),
                    m.path("recall_at_k").asDouble(),
                    m.path("mrr").asDouble(),
                    m.path("faithfulness_avg").asDouble(),
                    m.path("relevance_avg").asDouble(),
                    m.path("latency_ms").path("avg").asText());
        }
    }

    /** 模型服务不可达（连接失败）时跳过，避免无本地模型的 CI 直接变红 */
    private static void assumeModelsReachable(EvalConfig config) {
        List<String> urls = new ArrayList<>();
        urls.add(modelsUrl(config.getJudge().getBaseUrl()));
        for (EvalConfig.Candidate candidate : config.getCandidates()) {
            urls.add(modelsUrl(candidate.getBaseUrl()));
        }
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        for (String url : urls) {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(8))
                        .GET()
                        .build();
                client.send(request, HttpResponse.BodyHandlers.discarding());
            } catch (Exception e) {
                assumeTrue(false, "模型服务不可达: " + url
                        + "（先运行 tools/start-ollama.ps1，或配置 EVAL_* 环境变量） -> " + e.getMessage());
            }
        }
    }

    private static String modelsUrl(String baseUrl) {
        String base = baseUrl == null ? "" : baseUrl.trim();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/v1/models";
    }
}
