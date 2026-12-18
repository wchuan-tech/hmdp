package com.xiangli.modules.ai.embedding;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 向量检索（语义补位）配置，对应 {@code xiangli.ai.embedding.*}。
 * <p>
 * 默认关闭，而且必须单独配一套 embedding 的 base-url / api-key：
 * 主模型走 DeepSeek（没有 /embeddings 接口），不能复用同一份配置。
 * 任何 OpenAI 兼容的 embedding 服务（OpenAI、DashScope、硅基流动等）都可以填进来。
 */
@Data
@Component
@ConfigurationProperties(prefix = "xiangli.ai.embedding")
public class EmbeddingProperties {

    /** 总开关：关闭时不会创建 embedding 模型，也不会加载向量库 */
    private boolean enabled = false;

    /** embedding 服务的根地址，必须是兼容 /v1/embeddings 的实现 */
    private String baseUrl = "https://api.openai.com";

    /** embedding 服务的 Key，只从环境变量注入 */
    private String apiKey = "";

    /** embedding 模型名 */
    private String model = "text-embedding-3-small";

    /** simple（本机文件）或 pgvector（共享 PostgreSQL 向量库）。 */
    private String vectorStore = "simple";

    private String vectorJdbcUrl = "jdbc:postgresql://127.0.0.1:15432/xiangli_vectors";
    private String vectorJdbcUsername = "xiangli";
    private String vectorJdbcPassword = "";
    private int vectorDimensions = 1536;

    /** 向量维度，部分模型需要显式指定；为空则用服务端默认 */
    private Integer dimensions;

    /** 单次语义检索的耗时上限（毫秒），超时直接跳过，不影响主链路 */
    private int timeoutMillis = 1500;

    /** 向量库落盘路径（JSON） */
    private String storePath = "../data/vector/shops.json";

    /** 增量水位文件路径 */
    private String metaPath = "../data/vector/meta.json";

    /** 重建索引的接口超时（毫秒）：外部服务不可达时不能让请求挂着 */
    private int indexTimeoutMillis = 60000;

    /** 单次重建最多处理多少家店，避免一条命令打爆 embedding 配额 */
    private int indexBatchLimit = 200;
}
