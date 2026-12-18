package com.xiangli.modules.ai.embedding;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.io.File;

/**
 * embedding 模型与向量库的装配。
 * <p>
 * 只有「开关打开 + 配了 Key」才创建这两个 bean：
 * 没配齐时容器里没有 EmbeddingModel，索引与检索组件会自动降级，
 * 不会出现「启动时报缺 Key」这种把可选能力变成故障的情况。
 * <p>
 * 用独立的 {@link OpenAiApi} 实例，不复用 {@code spring.ai.openai.*}——
 * 那套指向 DeepSeek，没有 embedding 能力。
 * <p>
 * 向量库选 {@link SimpleVectorStore}：进程内 + 落盘 JSON，零额外组件，
 * 和项目「一条命令跑起来」的风格一致；代价是单机、规模有限、多实例不共享。
 */
@Slf4j
@Configuration
public class EmbeddingConfig {

    /** 开关与 Key 必须同时满足，两个条件都写在注解里，避免半配置状态 */
    private static final String CONDITION =
            "'${xiangli.ai.embedding.enabled:false}' == 'true' and '${xiangli.ai.embedding.api-key:}' != ''";

    @Bean
    @ConditionalOnExpression(CONDITION)
    public EmbeddingModel aiEmbeddingModel(EmbeddingProperties properties) {
        // 显式设超时：embedding 服务不可达时，默认客户端可能一直挂着，
        // 会把重建索引的请求（和线程）拖死
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(java.time.Duration.ofSeconds(3));
        // 读超时给足：本地 Ollama 冷启动要把 bge-m3 加载进显存（实测十几秒），
        // 读超时设成 3×timeout 会在第一次调用时被误判成失败；
        // 查询层的 3 秒软超时由 ShopVectorIndexer 的 future 控制，这里只负责不提前掐断 HTTP。
        factory.setReadTimeout(java.time.Duration.ofMillis(
                Math.max(30_000L, properties.getTimeoutMillis() * 10L)));
        RestClient.Builder restClientBuilder = RestClient.builder().requestFactory(factory);

        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(properties.getBaseUrl())
                .apiKey(properties.getApiKey())
                .restClientBuilder(restClientBuilder)
                .build();
        OpenAiEmbeddingOptions options = OpenAiEmbeddingOptions.builder()
                .model(properties.getModel())
                .dimensions(properties.getDimensions())
                .build();
        log.info("向量检索已启用：model={}，baseUrl={}", properties.getModel(), properties.getBaseUrl());
        return new OpenAiEmbeddingModel(api, MetadataMode.EMBED, options);
    }

    @Bean
    @ConditionalOnExpression(CONDITION)
    @ConditionalOnProperty(prefix = "xiangli.ai.embedding", name = "vector-store", havingValue = "simple", matchIfMissing = true)
    public SimpleVectorStore aiVectorStore(EmbeddingModel embeddingModel, EmbeddingProperties properties) {
        SimpleVectorStore store = SimpleVectorStore.builder(embeddingModel).build();
        File file = new File(properties.getStorePath());
        if (file.isFile()) {
            try {
                store.load(file);
                log.info("向量库已从 {} 加载", file.getAbsolutePath());
            } catch (Exception e) {
                // 文件损坏不应该阻塞启动，当成空库重新建
                log.warn("向量库加载失败，将重建：{}", e.getMessage());
            }
        }
        return store;
    }
}
