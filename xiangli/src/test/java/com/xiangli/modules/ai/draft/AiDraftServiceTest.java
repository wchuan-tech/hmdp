package com.xiangli.modules.ai.draft;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.BlogDraft;
import com.xiangli.modules.ai.json.JsonExtractor;
import com.xiangli.modules.ai.prompt.AiPromptFactory;
import com.xiangli.modules.shop.service.IShopService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 草稿解析容错测试：
 * 模型在 JSON 前后加解释、字段缺失、完全不是 JSON 时，都不能抛异常。
 */
class AiDraftServiceTest {

    private final AiDraftService service = new AiDraftService(
            mock(AiProperties.class), mock(AiClient.class), mock(IShopService.class),
            new AiPromptFactory(), new JsonExtractor(new ObjectMapper()));

    @Test
    @DisplayName("前后带解释文字：也能抠出 JSON")
    void parses_json_with_surrounding_text() {
        String answer = "好的，这是草稿：\n{\"title\":\"巷口咖啡探店\",\"content\":\"环境安静，适合办公。\"}\n希望有用。";

        BlogDraft draft = service.parseDraft(answer);

        assertEquals("巷口咖啡探店", draft.title());
        assertEquals("环境安静，适合办公。", draft.content());
        assertTrue(!draft.fallback());
    }

    @Test
    @DisplayName("标题超长：截断到 20 字")
    void truncates_long_title() {
        String longTitle = "很".repeat(30);
        BlogDraft draft = service.parseDraft("{\"title\":\"" + longTitle + "\",\"content\":\"正文\"}");

        // Hutool 的 maxLength 会保留 20 字并追加 "..."，所以上限是 23
        assertTrue(draft.title().length() <= 23 && draft.title().length() < 30);
    }

    @Test
    @DisplayName("缺字段 / 不是 JSON：返回 null，交给上层降级")
    void returns_null_when_not_parseable() {
        assertNull(service.parseDraft("这根本不是 JSON"));
        assertNull(service.parseDraft("{\"title\":\"只有标题\"}"));
        assertNull(service.parseDraft("{\"title\":\"\",\"content\":\"\"}"));
        assertNull(service.parseDraft(null));
    }
}
