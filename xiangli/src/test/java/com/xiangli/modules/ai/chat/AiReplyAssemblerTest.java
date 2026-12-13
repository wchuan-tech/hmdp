package com.xiangli.modules.ai.chat;

import com.xiangli.modules.ai.dto.ChatLink;
import com.xiangli.modules.shop.entity.Shop;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 回复组装测试：sources 去重保序、links 按 id 去重。
 */
class AiReplyAssemblerTest {

    private final AiReplyAssembler assembler = new AiReplyAssembler();

    @Test
    @DisplayName("collectSources：预检索在前，流程触达在后，重复只留一次")
    void collect_sources_dedupes_in_order() {
        List<Shop> related = List.of(shop(1L, "A"), shop(2L, "B"));
        List<Shop> touched = List.of(shop(2L, "B"), shop(3L, "C"), shop(1L, "A"));

        List<String> sources = assembler.collectSources(related, touched);

        assertEquals(List.of("A", "B", "C"), sources);
    }

    @Test
    @DisplayName("mergeLinks：按 id 去重，保留先加入的")
    void merge_links_dedupes_by_id() {
        List<ChatLink> links = new ArrayList<>();
        links.add(assembler.toLink(shop(1L, "A")));

        assembler.mergeLinks(links, List.of(shop(1L, "A"), shop(2L, "B")));

        assertEquals(2, links.size());
        assertEquals(1L, links.get(0).id());
        assertEquals("#/shop/1", links.get(0).url());
    }

    private static Shop shop(Long id, String name) {
        Shop shop = new Shop();
        shop.setId(id);
        shop.setName(name);
        return shop;
    }
}
