package com.xiangli.modules.ai.service.impl;

import com.xiangli.modules.ai.embedding.ShopVectorIndexer;
import com.xiangli.modules.shop.entity.Shop;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 语义补位的合并规则测试：
 * 命中够 3 家不走向量、结果去重、总数封顶 5 家、看单店时不补位。
 */
class AiServiceImplSemanticTest {

    private ShopVectorIndexer indexer;
    private AiServiceImpl service;

    @BeforeEach
    void setUp() {
        indexer = mock(ShopVectorIndexer.class);
        service = new AiServiceImpl();
        ReflectionTestUtils.setField(service, "shopVectorIndexer", indexer);
    }

    @Test
    @DisplayName("关键词已命中 3 家：不走向量")
    void keeps_keyword_result_when_enough() {
        List<Shop> related = List.of(shop(1L), shop(2L), shop(3L));

        List<Shop> merged = service.mergeSemantic(related, "火锅", true);

        assertEquals(3, merged.size());
        verify(indexer, never()).lookup(anyString(), anyInt());
    }

    @Test
    @DisplayName("关键词只有 1 家：用向量补齐，并按 shopId 去重")
    void fills_when_keyword_result_is_thin() {
        when(indexer.lookup("火锅", 5)).thenReturn(List.of(shop(1L), shop(2L), shop(3L)));

        List<Shop> merged = service.mergeSemantic(List.of(shop(1L)), "火锅", true);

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

        List<Shop> merged = service.mergeSemantic(List.of(shop(1L)), "火锅", true);

        assertEquals(5, merged.size());
    }

    @Test
    @DisplayName("正在看某家店时不补位")
    void skips_when_viewing_one_shop() {
        List<Shop> merged = service.mergeSemantic(List.of(shop(1L)), "火锅", false);

        assertEquals(1, merged.size());
        verify(indexer, never()).lookup(anyString(), anyInt());
    }

    private static Shop shop(Long id) {
        Shop shop = new Shop();
        shop.setId(id);
        shop.setName("店" + id);
        return shop;
    }
}
