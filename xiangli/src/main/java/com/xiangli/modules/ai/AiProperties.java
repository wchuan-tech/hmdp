package com.xiangli.modules.ai;

import cn.hutool.core.util.StrUtil;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AI 能力配置，对应 application.yaml 里的 {@code xiangli.ai.*}。
 * <p>
 * 走的是 OpenAI 兼容的 /chat/completions 协议：默认指向 DeepSeek，
 * 换成 OpenAI / 通义 / 本地 vLLM 只需要改 base-url 和 model。
 * <p>
 * Key 不要写进仓库：配置里写 {@code ${XIANGLI_AI_KEY:}}，运行时用环境变量注入。
 * 没有 Key 时不会报错，接口退化为「规则兜底」结果，保证演示环境可用。
 */
@Data
@Component
@ConfigurationProperties(prefix = "xiangli.ai")
public class AiProperties {

    /** 总开关，关掉后所有 AI 接口直接走兜底 */
    private boolean enabled = true;

    /** OpenAI 兼容的接口根地址，例如 https://api.deepseek.com */
    private String baseUrl = "https://api.deepseek.com";

    /** API Key，为空时视为未启用（走兜底） */
    private String apiKey = "";

    /** 模型名，例如 deepseek-chat、gpt-4o-mini */
    private String model = "deepseek-chat";

    /** 可选视觉模型名，必须是当前 OpenAI 兼容服务端实际支持图像输入的模型。 */
    private String visionModel = "";

    /** 建连超时；由 AiHttpClientConfig 绑定到 Spring AI 的 RestClient */
    private int connectTimeoutMillis = 5000;

    /**
     * 读超时；由 AiHttpClientConfig 绑定到 Spring AI 的 RestClient。
     * 单次调用上界需与 agentTimeoutMillis 对齐：maxAttempts=1 时 20s + connect 5s ≤ 25s。
     */
    private int readTimeoutMillis = 20000;

    /** 店铺评价摘要的缓存时间（秒），默认 6 小时 */
    private int summaryCacheSeconds = 21600;

    /** 生成摘要时最多喂多少条评价，太多会超上下文也没必要 */
    private int commentLimit = 30;

    /** 单条评价截断长度，避免一条长评把上下文占满 */
    private int commentMaxChars = 120;

    /** 单 Agent 循环里工具调用次数的上限（软上限：超限后先注入终止指令，再超才降级） */
    private int agentMaxSteps = 4;

    /** 软预算（毫秒）：只在单次模型调用与每次工具执行前检查，不保证在预算处硬中断 */
    private int agentTimeoutMillis = 25000;

    /** 舱壁：限制同时进行的 AI 调用，防止慢调用占满 Tomcat 线程 */
    private Bulkhead bulkhead = new Bulkhead();

    /** 重建向量索引的 token；配了就必须带 X-Reindex-Token 请求头 */
    private String reindexToken = "";

    /** 服务端会话记忆（关闭时行为与「前端回放历史」完全一致） */
    private Memory memory = new Memory();

    private Context context = new Context();

    /** 输出护栏：只读已有 observation 的事实校验，不替代确定性守卫 */
    private com.xiangli.modules.ai.agent.guard.GuardConfig guard =
            new com.xiangli.modules.ai.agent.guard.GuardConfig();

    /** 模型能力矩阵：按 xiangli.ai.model 选择预设，yaml 可覆盖 */
    private Capabilities capabilities = new Capabilities();

    /** 人工确认机制配置 */
    private Actions actions = new Actions();

    @Data
    public static class Capabilities {
        /** 按模型名的预设覆盖（未配置的字段回落到内置预设） */
        private Map<String, Preset> presets = new LinkedHashMap<>();
        /** 全局覆盖当前模型能力（非空时优先于预设） */
        private Boolean supportsTools;
        private Boolean supportsJsonOutput;
        private Boolean supportsReasoning;
        private Integer maxContextTokens;
        private Integer maxOutputTokens;
        /** 是否对结构化调用发送 response_format=json_object（DeepSeek 只支持 json_object，不支持 json_schema） */
        private boolean jsonObjectMode = false;
        /** 思考模式模型走工具调用时是否通过 thinking.type=disabled 关闭思考（当前 Spring AI 不回传 reasoning_content） */
        private boolean disableThinkingWithTools = true;
        /** 思考模式模型的护栏/重写/草稿/摘要等结构化调用是否也关闭思考（默认关闭以控制延迟和成本） */
        private boolean disableThinkingForStructured = true;

        @Data
        public static class Preset {
            private Boolean supportsTools;
            private Boolean supportsJsonOutput;
            private Boolean supportsReasoning;
            private Integer maxContextTokens;
            private Integer maxOutputTokens;
        }
    }

    @Data
    public static class Actions {
        /** 是否注册演示写工具 favoriteShop；默认关闭 */
        private boolean sampleEnabled = false;
        /** 待确认动作在 Redis 中的存活时间（秒），默认 5 分钟 */
        private int pendingTtlSeconds = 300;
        /** 确认后“执行中”短租约（秒）；租约过期但未 finalize 时按状态未知处理，禁止自动重领写操作 */
        private int claimLeaseSeconds = 60;
        /** 终态 done 标记（executed/failed/cancelled）的独立 TTL（秒），默认 24 小时 */
        private int doneTtlSeconds = 86400;
    }

    @Data
    public static class Context {
        private int maxPromptTokens = 8000;
        private int reserveCompletionTokens = 1024;
        private int safetyMarginPercent = 15;
        private int recentTurns = 4;
        private int maxMessageChars = 2000;
        private boolean summaryEnabled = true;
        private int summaryTimeoutMillis = 3000;
        private int maxSummaryChars = 800;
        private int maxHistoryMessages = 60;

        public int promptBudget() {
            long available = Math.max(0L, (long) maxPromptTokens - Math.max(0, reserveCompletionTokens));
            return (int) (available * (100 - Math.clamp(safetyMarginPercent, 0, 100)) / 100);
        }
    }

    /** AI 会话记忆配置，对应 {@code xiangli.ai.memory.*} */
    @Data
    public static class Memory {

        /** 总开关；默认关闭，只有显式开启才启用服务端会话 */
        private boolean enabled = false;

        /** 摘要来源的原文条数上限（user + assistant 合计），不等于送给模型的条数 */
        private int maxMessages = 40;

        /** 最多同时保留多少个会话，超出按 LRU 淘汰，防止内存无限增长 */
        private int maxConversations = 1000;

        /** lru（单实例）或 redis（跨实例、重启可恢复）。 */
        private String store = "lru";

        /** Redis 会话闲置过期时间，避免永久保留会话数据。 */
        private int ttlDays = 30;
    }

    /** AI 舱壁配置，对应 {@code xiangli.ai.bulkhead.*} */
    @Data
    public static class Bulkhead {

        /** 最多允许多少个 AI 请求同时调用模型 */
        private int maxConcurrent = 16;

        /** 拿不到许可时最多等多久（毫秒）；0 = 立即降级，不排队 */
        private long waitMillis = 0;
    }

    /**
     * 是否具备真实调用能力。
     * <p>
     * 关掉开关或没配 Key 都返回 false，业务层据此走兜底逻辑而不是抛异常。
     */
    public boolean usable() {
        return enabled && StrUtil.isNotBlank(apiKey);
    }
}
