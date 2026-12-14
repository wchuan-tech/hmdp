package com.xiangli.modules.ai.embedding;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.service.IShopService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 店铺向量索引：建索引 + 语义检索。
 * <p>
 * 只做「补位」：关键词检索（区域 + 品类 SQL like）命中不足时才用它，
 * 命中够 3 家就完全不走 embedding，省一次调用和几百毫秒。
 * <p>
 * 三个约束：
 * <ul>
 *   <li><b>不自动全量嵌入</b>：启动时只从磁盘加载已有向量，重建必须显式调接口；</li>
 *   <li><b>增量</b>：按 {@code tb_shop.update_time} 水位只处理变更行，并清理已删除的店；</li>
 *   <li><b>超时即跳过</b>：检索限时 1.5 秒，超时/异常都返回空列表，绝不影响主链路。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShopVectorIndexer {

    private static final double SIMILARITY_THRESHOLD = 0.45;

    private final ObjectProvider<SimpleVectorStore> vectorStoreProvider;
    private final EmbeddingProperties properties;
    private final IShopService shopService;
    private final ShopIndexWriter writer;

    /** 建索引专用单线程：同一时刻只允许一个重建任务，且超时后接口不跟着挂住 */
    private final ExecutorService indexExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ai-vector-index");
        thread.setDaemon(true);
        return thread;
    });

    private final AtomicBoolean indexRunning = new AtomicBoolean(false);

    /** 检索专用线程池：超时要能放弃，不能占着 Tomcat 线程 */
    private final ExecutorService lookupExecutor = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "ai-vector-lookup");
        thread.setDaemon(true);
        return thread;
    });

    public boolean enabled() {
        return properties.isEnabled() && vectorStoreProvider.getIfAvailable() != null;
    }

    /**
     * 增量重建一批店铺的向量。
     *
     * @param limit 本次最多处理多少家；<=0 时用配置里的默认值
     * @return 摘要：处理了几家、删了几家、水位推进到哪
     */
    public Map<String, Object> reindex(int limit) {
        Map<String, Object> summary = new LinkedHashMap<>();
        SimpleVectorStore store = vectorStoreProvider.getIfAvailable();
        if (!properties.isEnabled() || store == null) {
            summary.put("enabled", false);
            summary.put("message", "向量检索未启用（xiangli.ai.embedding.enabled=false 或未配 api-key）");
            return summary;
        }

        if (!indexRunning.compareAndSet(false, true)) {
            summary.put("enabled", true);
            summary.put("message", "已有重建任务在执行，请稍后再试");
            return summary;
        }

        Future<Map<String, Object>> task = indexExecutor.submit(() -> {
            try {
                return writer.writeBatch(limit, store);
            } finally {
                indexRunning.set(false);
            }
        });
        try {
            return task.get(properties.getIndexTimeoutMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // 外部 embedding 服务可能彻底不可达；接口不能跟着挂住，任务自己跑完为止
            log.warn("向量索引重建超时（{} ms），本次放弃", properties.getIndexTimeoutMillis());
            Map<String, Object> timeout = new LinkedHashMap<>();
            timeout.put("enabled", true);
            timeout.put("timeout", true);
            timeout.put("message", "重建超时，可能是 embedding 服务不可达");
            return timeout;
        } catch (Exception e) {
            // embedding 服务挂了、额度超了都不该让接口 500：返回错误摘要，主链路照常可用
            log.warn("向量索引重建失败：{}", e.getMessage());
            summary.put("enabled", true);
            summary.put("error", e.getMessage());
            return summary;
        }
    }

    /**
     * 语义检索。
     * <p>
     * 任何异常、超时都返回空列表——调用方拿到空列表就继续用关键词结果。
     */
    public List<Shop> lookup(String query, int topK) {
        if (!enabled() || StrUtil.isBlank(query)) {
            return List.of();
        }
        SimpleVectorStore store = vectorStoreProvider.getIfAvailable();
        Future<List<Shop>> future = lookupExecutor.submit(() -> {
            List<Document> documents = store.similaritySearch(SearchRequest.builder()
                    .query(query)
                    .topK(Math.max(1, topK))
                    .similarityThreshold(SIMILARITY_THRESHOLD)
                    .build());
            if (documents == null || documents.isEmpty()) {
                return List.of();
            }
            List<Long> ids = new ArrayList<>();
            for (Document document : documents) {
                Object shopId = document.getMetadata().get("shopId");
                if (shopId != null) {
                    ids.add(Long.parseLong(String.valueOf(shopId)));
                }
            }
            if (ids.isEmpty()) {
                return List.of();
            }
            Map<Long, Shop> byId = new HashMap<>();
            for (Shop shop : shopService.listByIds(ids)) {
                byId.put(shop.getId(), shop);
            }
            // 按相似度顺序返回，链接与来源都来自真实记录
            return ids.stream().map(byId::get).filter(Objects::nonNull).toList();
        });
        try {
            return future.get(Math.max(300, properties.getTimeoutMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            log.warn("语义检索超时（{} ms），本次跳过", properties.getTimeoutMillis());
            return List.of();
        } catch (Exception e) {
            log.warn("语义检索失败，本次跳过：{}", e.getMessage());
            return List.of();
        }
    }

    @PreDestroy
    public void shutdown() {
        lookupExecutor.shutdownNow();
        indexExecutor.shutdownNow();
    }
}
