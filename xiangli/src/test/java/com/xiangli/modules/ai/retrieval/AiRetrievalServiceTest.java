package com.xiangli.modules.ai.retrieval;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.embedding.ShopVectorIndexer;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.service.IShopService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 检索规则测试：关键词命中（忽略大小写）与语义补位的边界。
 * <p>
 * 语义部分从旧的 {@code AiServiceImplSemanticTest} 迁移过来，断言不变：
 * ≥3 家不走向量、结果去重、总数封顶 5、看单店不补位。
 */
class AiRetrievalServiceTest {

    private final IShopService shops = mock(IShopService.class);
    private ShopVectorIndexer indexer;
    private AiRetrievalService retrieval;

    @BeforeEach
    void setUp() {
        indexer = mock(ShopVectorIndexer.class);
        retrieval = new AiRetrievalService(shops, indexer);
    }

    @Test
    @DisplayName("firstHit：忽略大小写，返回命中的原词")
    void first_hit_ignores_case() {
        List<String> words = List.of("KTV", "火锅");

        assertEquals("KTV", AiRetrievalService.firstHit("附近有ktv吗", words));
        assertEquals("火锅", AiRetrievalService.firstHit("想吃火锅", words));
        assertNull(AiRetrievalService.firstHit("随便看看", words));
        assertNull(AiRetrievalService.firstHit(null, words));
    }

    @Test
    @DisplayName("关键词已命中 3 家：不走向量")
    void keeps_keyword_result_when_enough() {
        List<Shop> related = List.of(shop(1L), shop(2L), shop(3L));

        List<Shop> merged = recommend(related);

        assertEquals(3, merged.size());
        verify(indexer, never()).lookup(anyString(), anyInt());
    }

    @Test
    @DisplayName("关键词只有 1 家：用向量补齐，并按 shopId 去重")
    void fills_when_keyword_result_is_thin() {
        when(indexer.lookup("火锅", 5)).thenReturn(List.of(shop(1L), shop(2L), shop(3L)));

        List<Shop> merged = recommend(List.of(shop(1L)));

        assertEquals(3, merged.size());
        assertEquals(List.of(1L, 2L, 3L), merged.stream().map(Shop::getId).toList());
    }

    @Test
    @DisplayName("补齐后仍封顶 5 家")
    void caps_merged_result_at_five() {
        List<Shop> semantic = new ArrayList<>();
        for (long id = 1; id <= 6; id++) {
            semantic.add(shop(id));
        }
        when(indexer.lookup("火锅", 5)).thenReturn(semantic);

        List<Shop> merged = recommend(List.of(shop(1L)));

        assertEquals(5, merged.size());
    }

    @Test
    @DisplayName("正在看某家店时不补位")
    void skips_when_viewing_one_shop() {
        var result = retrieval.retrieve(List.of(new ChatMessage("user", "火锅")), "火锅", 1L);

        assertTrue(result.shops().isEmpty());
        assertFalse(result.searched());
        verifyNoInteractions(shops, indexer);
    }

    @Test
    void semanticOnlyDoesNotClaimKeywordSearch() {
        Shop match = shop(7L);
        when(indexer.lookup("聚餐去哪", 5)).thenReturn(List.of(match));

        var result = retrieval.retrieve(List.of(new ChatMessage("user", "聚餐去哪")), "聚餐去哪", null);

        assertFalse(result.searched());
        assertNull(result.fallbackNote());
        assertEquals(List.of(match), result.shops());
        verifyNoInteractions(shops);
    }

    @Test
    void genreFallbackPreservesWarningAndSkipsEmbeddingWhenFull() {
        List<Shop> alternatives = List.of(shop(1L), shop(2L), shop(3L));
        when(shops.list(any(Wrapper.class))).thenReturn(List.of()).thenReturn(alternatives);

        var result = retrieval.retrieve(List.of(new ChatMessage("user", "火锅"),
                new ChatMessage("user", "临桂呢")), "临桂呢", null);

        assertTrue(result.searched());
        assertTrue(result.fallbackNote().contains("不是火锅店"));
        assertEquals(alternatives, result.shops());
        verifyNoInteractions(indexer);
    }

    private List<Shop> recommend(List<Shop> matches) {
        when(shops.list(any(Wrapper.class))).thenReturn(matches);
        var result = retrieval.retrieve(List.of(new ChatMessage("user", "火锅")), "火锅", null);
        assertTrue(result.searched());
        assertNull(result.fallbackNote());
        return result.shops();
    }

    private static Shop shop(Long id) {
        Shop shop = new Shop();
        shop.setId(id);
        shop.setName("店" + id);
        return shop;
    }
}
