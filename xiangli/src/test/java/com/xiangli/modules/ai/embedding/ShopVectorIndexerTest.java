package com.xiangli.modules.ai.embedding;

import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.entity.ShopType;
import com.xiangli.modules.shop.service.IShopService;
import com.xiangli.modules.shop.service.IShopTypeService;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 向量索引与语义检索的测试。
 * <p>
 * 用假 embedding 模型（按文本里有没有「火锅」返回固定向量），不联网；
 * 验证的是索引构建、排序、增量删除，以及「embedding 挂了就返回空」这条降级。
 */
class ShopVectorIndexerTest {

    private EmbeddingProperties properties;
    private IShopService shopService;
    private IShopTypeService shopTypeService;
    private SimpleVectorStore store;
    private ObjectProvider<VectorStore> provider;
    private ShopVectorIndexer indexer;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        properties = new EmbeddingProperties();
        properties.setEnabled(true);
        properties.setTimeoutMillis(800);
        properties.setIndexBatchLimit(50);
        properties.setStorePath("target/test-vector/shops.json");
        properties.setMetaPath("target/test-vector/meta.json");
        deleteRecursively(new File("target/test-vector"));

        shopService = mock(IShopService.class);
        shopTypeService = mock(IShopTypeService.class);
        when(shopTypeService.list()).thenReturn(List.of());

        store = SimpleVectorStore.builder(new FakeEmbeddingModel(false)).build();
        provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(store);

        ObjectProvider<JdbcTemplate> jdbcProvider = mock(ObjectProvider.class);
        ShopIndexWriter writer = new ShopIndexWriter(properties, shopService, shopTypeService,
                new ObjectMapper(), jdbcProvider);
        indexer = new ShopVectorIndexer(provider, properties, shopService, writer);
    }

    @AfterEach
    void tearDown() {
        indexer.shutdown();
    }

    @Test
    @DisplayName("建索引：两家店入库，查询「火锅」时同类排第一")
    void reindex_then_lookup_returns_best_match() {
        Shop hotpot = shop(1L, "蜀大侠火锅", "临桂");
        Shop cafe = shop(2L, "巷口咖啡", "七星");
        givenShops(List.of(hotpot, cafe));
        when(shopService.listByIds(anyList())).thenReturn(List.of(hotpot, cafe));

        Map<String, Object> summary = indexer.reindex(10);
        List<Shop> result = indexer.lookup("火锅", 5);

        assertEquals(2, summary.get("indexed"));
        assertFalse(result.isEmpty());
        assertEquals("蜀大侠火锅", result.get(0).getName());
    }

    @Test
    @DisplayName("增量删除：库里没了的店会从索引中移除")
    void reindex_removes_missing_shops() {
        Shop one = shop(1L, "蜀大侠火锅", "临桂");
        Shop two = shop(2L, "巷口咖啡", "七星");
        givenShops(List.of(one, two));
        when(shopService.listByIds(anyList())).thenReturn(List.of(one, two));
        indexer.reindex(10);

        // 第二次：2 号店已经下架
        givenShops(List.of());
        when(shopService.listByIds(anyList())).thenReturn(List.of(one));
        Map<String, Object> summary = indexer.reindex(10);

        assertEquals(1, summary.get("removed"));
    }

    @Test
    @DisplayName("embedding 抛异常：检索返回空，不往外抛")
    void embedding_failure_returns_empty() {
        SimpleVectorStore brokenStore = SimpleVectorStore.builder(new FakeEmbeddingModel(true)).build();
        when(provider.getIfAvailable()).thenReturn(brokenStore);

        List<Shop> result = indexer.lookup("火锅", 5);

        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("未启用：reindex 直接返回 enabled=false，lookup 不查库")
    void disabled_does_nothing() {
        properties.setEnabled(false);

        Map<String, Object> summary = indexer.reindex(10);

        assertEquals(false, summary.get("enabled"));
        assertTrue(indexer.lookup("火锅", 5).isEmpty());
        verify(shopService, never()).listByIds(anyList());
    }

    private void givenShops(List<Shop> shops) {
        when(shopService.list(org.mockito.ArgumentMatchers.<Wrapper<Shop>>any())).thenReturn(shops);
    }

    private static Shop shop(Long id, String name, String area) {
        Shop shop = new Shop();
        shop.setId(id);
        shop.setName(name);
        shop.setArea(area);
        shop.setTypeId(1L);
        shop.setScore(45);
        shop.setAvgPrice(60L);
        shop.setComments(10);
        return shop;
    }

    private static void deleteRecursively(File file) {
        if (!file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }

    /** 假模型：含「火锅」→ [1,0]，否则 [0,1]；fail=true 时直接抛异常 */
    static class FakeEmbeddingModel implements EmbeddingModel {

        private final boolean fail;

        FakeEmbeddingModel(boolean fail) {
            this.fail = fail;
        }

        @Override
        public EmbeddingResponse call(EmbeddingRequest request) {
            if (fail) {
                throw new IllegalStateException("embedding 服务不可用");
            }
            List<Embedding> embeddings = new ArrayList<>();
            List<String> inputs = request.getInstructions();
            for (int i = 0; i < inputs.size(); i++) {
                embeddings.add(new Embedding(vector(inputs.get(i)), i));
            }
            return new EmbeddingResponse(embeddings);
        }

        @Override
        public float[] embed(Document document) {
            if (fail) {
                throw new IllegalStateException("embedding 服务不可用");
            }
            return vector(document.getText());
        }

        @Override
        public float[] embed(String text) {
            if (fail) {
                throw new IllegalStateException("embedding 服务不可用");
            }
            return vector(text);
        }

        private static float[] vector(String text) {
            return text != null && text.contains("火锅") ? new float[]{1f, 0f} : new float[]{0f, 1f};
        }
    }
}
