package com.xiangli.evaluation;

import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.embedding.ShopVectorIndexer;
import com.xiangli.modules.ai.retrieval.AiRetrievalService;
import com.xiangli.modules.shop.entity.Shop;

import java.util.List;
import java.util.Locale;

/**
 * 复用现有 RAG 检索：
 * <ul>
 *   <li>{@code hybrid}：{@link AiRetrievalService#retrieve}（关键词 + 语义补位）；</li>
 *   <li>{@code semantic}：{@link ShopVectorIndexer#lookup}（纯向量，topK 可配）。</li>
 * </ul>
 * 不修改核心检索代码；阈值（0.45）与 hybrid 上限（5 家）按现状使用。
 */
public class EvalRetrieval {

    private final AiRetrievalService aiRetrievalService;
    private final ShopVectorIndexer shopVectorIndexer;

    public EvalRetrieval(AiRetrievalService aiRetrievalService, ShopVectorIndexer shopVectorIndexer) {
        this.aiRetrievalService = aiRetrievalService;
        this.shopVectorIndexer = shopVectorIndexer;
    }

    public List<Shop> retrieve(EvalConfig.Retrieval cfg, String query) {
        EvalConfig.Retrieval retrieval = cfg == null ? new EvalConfig.Retrieval() : cfg;
        int topK = Math.max(1, retrieval.getTopK());
        String strategy = retrieval.getStrategy() == null
                ? "hybrid" : retrieval.getStrategy().trim().toLowerCase(Locale.ROOT);

        List<Shop> shops;
        switch (strategy) {
            case "hybrid" -> shops = aiRetrievalService
                    .retrieve(List.of(new ChatMessage("user", query)), query, null)
                    .shops();
            case "semantic" -> shops = shopVectorIndexer.lookup(query, topK);
            default -> throw new IllegalArgumentException(
                    "不支持的检索策略: " + strategy + "（仅支持 hybrid / semantic）");
        }
        if (shops == null || shops.isEmpty()) {
            return List.of();
        }
        return shops.stream().limit(topK).toList();
    }
}
