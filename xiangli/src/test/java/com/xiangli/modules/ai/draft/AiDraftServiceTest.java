package com.xiangli.modules.ai.draft;

import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.BlogDraft;
import com.xiangli.modules.ai.dto.BlogDraftOutput;
import com.xiangli.modules.ai.prompt.AiPromptFactory;
import com.xiangli.modules.shop.service.IShopService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Structured Output 映射与业务字段校验测试。
 */
class AiDraftServiceTest {

    private final AiDraftService service = new AiDraftService(
            mock(AiProperties.class), mock(AiClient.class), mock(IShopService.class),
            new AiPromptFactory());

    @Test
    @DisplayName("结构化字段映射为草稿")
    void maps_structured_output() {
        BlogDraft draft = service.parseDraft(new BlogDraftOutput("巷口咖啡探店", "环境安静，适合办公。"));

        assertEquals("巷口咖啡探店", draft.title());
        assertEquals("环境安静，适合办公。", draft.content());
        assertTrue(!draft.fallback());
    }

    @Test
    @DisplayName("标题超长：截断到 20 字")
    void truncates_long_title() {
        String longTitle = "很".repeat(30);
        BlogDraft draft = service.parseDraft(new BlogDraftOutput(longTitle, "正文"));

        // Hutool 的 maxLength 会保留 20 字并追加 "..."，所以上限是 23
        assertTrue(draft.title().length() <= 23 && draft.title().length() < 30);
    }

    @Test
    @DisplayName("必填字段缺失：返回 null，交给上层降级")
    void returns_null_when_required_fields_are_missing() {
        assertNull(service.parseDraft(new BlogDraftOutput("只有标题", null)));
        assertNull(service.parseDraft(new BlogDraftOutput("", "")));
        assertNull(service.parseDraft(null));
    }
}
