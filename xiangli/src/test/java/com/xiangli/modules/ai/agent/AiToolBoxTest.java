package com.xiangli.modules.ai.agent;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.xiangli.modules.content.entity.Blog;
import com.xiangli.modules.content.service.IBlogService;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.service.IShopService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AiToolBoxTest {
    private final IShopService shops = mock(IShopService.class);
    private final IBlogService blogs = mock(IBlogService.class);
    private final AiToolBox tools = new AiToolBox(shops, blogs);

    @Test
    void hotBlogsFetchesShopsOnceAndKeepsFirstMentionOrder() {
        Shop a = new Shop();
        a.setId(1L);
        a.setName("甲店");
        Shop b = new Shop();
        b.setId(2L);
        b.setName("乙店");
        when(blogs.list(any(Wrapper.class))).thenReturn(List.of(
                new Blog().setShopId(2L), new Blog().setShopId(1L), new Blog().setShopId(2L),
                new Blog().setShopId(3L).setTitle("下架店铺"), new Blog().setTitle("无关联")));
        when(shops.listByIds(List.of(2L, 1L, 3L))).thenReturn(List.of(a, b));
        List<Shop> links = new ArrayList<>();
        ToolContext context = mock(ToolContext.class);
        when(context.getContext()).thenReturn(Map.of(AiToolBox.SHOPS_KEY, links));

        String text = tools.hotBlogs(context);

        assertEquals(List.of(b, a), links);
        assertTrue(text.indexOf("乙店") < text.indexOf("甲店"));
        assertTrue(text.contains("下架店铺"));
        assertTrue(text.contains("无关联"));
        verify(shops).listByIds(List.of(2L, 1L, 3L));
        verifyNoMoreInteractions(shops);
    }

    @Test
    void noShopReferencesSkipDatabaseLookup() {
        when(blogs.list(any(Wrapper.class))).thenReturn(List.of(new Blog().setTitle("随笔")));
        assertTrue(tools.hotBlogs(null).contains("随笔"));
        verifyNoInteractions(shops);
    }
}
