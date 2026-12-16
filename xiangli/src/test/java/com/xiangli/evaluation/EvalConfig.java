package com.xiangli.evaluation;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 离线评估配置（{@code eval.*}），由 {@code application-eval.yml} + 环境变量绑定。
 * <p>
 * 全部模型参数（base-url / api-key / model）都只能来自配置或环境变量，不在代码里写死。
 */
@Data
public class EvalConfig {

    /** 数据集位置：classpath:eval/smoke-dataset.jsonl 或本地文件路径 */
    private String dataset = "classpath:eval/smoke-dataset.jsonl";

    /** 是否允许跑非冒烟数据集；为 false 时只允许 smoke-dataset.jsonl */
    private boolean allowFullDataset = false;

    /** 有界线程池大小（同一时刻最多几条用例） */
    private int concurrency = 3;

    /** 单条用例超时（毫秒） */
    private long caseTimeoutMs = 30_000L;

    /** 报告根目录：实际写到 <output-dir>/<yyyyMMdd-HHmmss>/ */
    private String outputDir = "target/eval-reports";

    /** 评估开始前是否调用现有索引接口（索引缺失时补建） */
    private boolean autoReindex = true;

    private Judge judge = new Judge();

    private List<Candidate> candidates = new ArrayList<>();

    @Data
    public static class Judge {
        private String baseUrl = "http://127.0.0.1:11434";
        private String apiKey = "ollama";
        private String model = "qwen2.5:3b";
        private long timeoutMs = 30_000L;
        /** 裁判温度固定 0.0，保证评分稳定 */
        private double temperature = 0.0;
        /** json_schema（默认，强制 JSON Schema）或 json_object */
        private String responseFormat = "json_schema";
        private int maxTokens = 512;
    }

    @Data
    public static class Candidate {
        private String name;
        private String baseUrl = "http://127.0.0.1:11434";
        private String apiKey = "ollama";
        private String model = "qwen2.5:3b";
        private long timeoutMs = 30_000L;
        private double temperature = 0.0;
        private int maxTokens = 512;
        private Retrieval retrieval = new Retrieval();
    }

    @Data
    public static class Retrieval {
        /** hybrid = 现有 AiRetrievalService#retrieve；semantic = ShopVectorIndexer#lookup */
        private String strategy = "hybrid";
        private int topK = 5;
    }
}
