package com.xiangli.modules.ai.embedding;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiangli.modules.ai.shop.ShopSearchQuery;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.entity.ShopType;
import com.xiangli.modules.shop.service.IShopService;
import com.xiangli.modules.shop.service.IShopTypeService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.File;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 执行一批增量写入并保存索引和进度。并发控制和等待超时由调用方负责。 */
@Slf4j
@Component
class ShopIndexWriter {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String DOC_ID_PREFIX = "shop-";

    private final EmbeddingProperties properties;
    private final IShopService shopService;
    private final IShopTypeService shopTypeService;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<JdbcTemplate> vectorJdbcTemplate;

    ShopIndexWriter(EmbeddingProperties properties, IShopService shopService,
                    IShopTypeService shopTypeService, ObjectMapper objectMapper,
                    @Qualifier("aiVectorJdbcTemplate") ObjectProvider<JdbcTemplate> vectorJdbcTemplate) {
        this.properties = properties;
        this.shopService = shopService;
        this.shopTypeService = shopTypeService;
        this.objectMapper = objectMapper;
        this.vectorJdbcTemplate = vectorJdbcTemplate;
    }

    Map<String, Object> writeBatch(int limit, VectorStore store) {
        int batchLimit = limit > 0 ? Math.min(limit, properties.getIndexBatchLimit()) : properties.getIndexBatchLimit();
        Meta meta = loadMeta();

        QueryWrapper<Shop> wrapper = ShopSearchQuery.eligible();
        if (StrUtil.isNotBlank(meta.lastUpdateTime)) {
            wrapper.gt("update_time", meta.lastUpdateTime);
        }
        wrapper.orderByAsc("update_time").last("LIMIT " + batchLimit);
        List<Shop> batch = shopService.list(wrapper);

        if (!batch.isEmpty()) {
            Map<Long, String> typeNames = loadTypeNames();
            List<Document> documents = batch.stream().map(shop -> toDocument(shop, typeNames)).toList();
            store.add(documents);
            Shop last = batch.getLast();
            if (last.getUpdateTime() != null) {
                meta.lastUpdateTime = last.getUpdateTime().format(TIME_FORMAT);
            }
            for (Shop shop : batch) {
                meta.shopIds.add(shop.getId());
            }
        }

        List<Long> removed = removeMissing(store, meta);
        meta.shopIds.removeAll(removed);
        saveMeta(meta);
        saveStore(store);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("enabled", true);
        summary.put("indexed", batch.size());
        summary.put("removed", removed.size());
        summary.put("totalShops", meta.shopIds.size());
        summary.put("lastUpdateTime", meta.lastUpdateTime);
        summary.put("hasMore", batch.size() >= batchLimit);
        log.info("向量索引更新：新增/更新 {}，删除 {}，累计 {}", batch.size(), removed.size(), meta.shopIds.size());
        return summary;
    }

    private Document toDocument(Shop shop, Map<Long, String> typeNames) {
        String text = String.format("%s｜%s｜%s｜%s｜评分 %.1f｜人均 %s 元｜%s 条评价｜营业时间 %s",
                shop.getName(),
                StrUtil.blankToDefault(shop.getArea(), "商圈未知"),
                typeNames.getOrDefault(shop.getTypeId(), "未分类"),
                StrUtil.blankToDefault(shop.getAddress(), "地址未知"),
                shop.getScore() == null ? 0 : shop.getScore() / 10.0,
                shop.getAvgPrice() == null ? "未知" : shop.getAvgPrice(),
                shop.getComments() == null ? 0 : shop.getComments(),
                StrUtil.blankToDefault(shop.getOpenHours(), "未知"));
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("shopId", shop.getId());
        return new Document(DOC_ID_PREFIX + shop.getId(), text, metadata);
    }

    private Map<Long, String> loadTypeNames() {
        Map<Long, String> names = new HashMap<>();
        try {
            for (ShopType type : shopTypeService.list()) {
                names.put(type.getId(), type.getName());
            }
        } catch (Exception e) {
            log.debug("读取店铺分类失败，索引里用「未分类」代替：{}", e.getMessage());
        }
        return names;
    }

    /** 索引里有、库里已经没了的店，从向量库删掉 */
    private List<Long> removeMissing(VectorStore store, Meta meta) {
        if (meta.shopIds.isEmpty()) {
            return List.of();
        }
        List<Long> known = new ArrayList<>(meta.shopIds);
        Set<Long> existing = new LinkedHashSet<>();
        int chunk = 500;
        for (int i = 0; i < known.size(); i += chunk) {
            List<Long> part = known.subList(i, Math.min(i + chunk, known.size()));
            for (Shop shop : shopService.listByIds(part)) {
                existing.add(shop.getId());
            }
        }
        List<Long> missing = known.stream().filter(id -> !existing.contains(id)).toList();
        if (!missing.isEmpty()) {
            store.delete(missing.stream().map(id -> DOC_ID_PREFIX + id).toList());
        }
        return missing;
    }

    private Meta loadMeta() {
        if ("pgvector".equalsIgnoreCase(properties.getVectorStore())) {
            JdbcTemplate jdbc = vectorJdbcTemplate.getIfAvailable();
            if (jdbc == null) return new Meta();
            try {
                Map<String, Object> row = jdbc.queryForMap(
                        "SELECT last_update_time, shop_ids FROM xiangli_ai_vector_state WHERE state_id=1");
                Meta meta = new Meta();
                meta.lastUpdateTime = (String) row.get("last_update_time");
                String ids = (String) row.get("shop_ids");
                if (StrUtil.isNotBlank(ids)) {
                    var type = objectMapper.getTypeFactory().constructCollectionType(Set.class, Long.class);
                    meta.shopIds = new LinkedHashSet<>(objectMapper.readValue(ids, type));
                }
                return meta;
            } catch (org.springframework.dao.EmptyResultDataAccessException ignored) {
                return new Meta();
            } catch (Exception e) {
                throw new IllegalStateException("读取共享向量索引进度失败", e);
            }
        }
        File file = new File(properties.getMetaPath());
        if (!file.isFile()) {
            return new Meta();
        }
        try {
            return objectMapper.readValue(file, Meta.class);
        } catch (Exception e) {
            log.warn("读取索引水位失败，按首次建索引处理：{}", e.getMessage());
            return new Meta();
        }
    }

    private void saveMeta(Meta meta) {
        if ("pgvector".equalsIgnoreCase(properties.getVectorStore())) {
            JdbcTemplate jdbc = vectorJdbcTemplate.getIfAvailable();
            if (jdbc == null) throw new IllegalStateException("共享向量库状态连接未配置");
            try {
                String ids = objectMapper.writeValueAsString(meta.shopIds);
                jdbc.update("INSERT INTO xiangli_ai_vector_state(state_id,last_update_time,shop_ids) VALUES(1,?,?) "
                                + "ON CONFLICT(state_id) DO UPDATE SET last_update_time=EXCLUDED.last_update_time, "
                                + "shop_ids=EXCLUDED.shop_ids",
                        meta.lastUpdateTime, ids);
            } catch (Exception e) {
                throw new IllegalStateException("保存共享向量索引进度失败", e);
            }
            return;
        }
        try {
            File file = new File(properties.getMetaPath());
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            objectMapper.writeValue(file, meta);
        } catch (Exception e) {
            log.warn("保存索引水位失败：{}", e.getMessage());
        }
    }

    private void saveStore(VectorStore store) {
        if (!(store instanceof SimpleVectorStore simpleStore)) return;
        try {
            File file = new File(properties.getStorePath());
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            simpleStore.save(file);
        } catch (Exception e) {
            log.warn("保存向量库失败：{}", e.getMessage());
        }
    }

    /** 索引水位：上次处理到的 update_time + 已经建过索引的店铺 id */
    public static class Meta {
        public String lastUpdateTime;
        public Set<Long> shopIds = new LinkedHashSet<>();
    }
}
