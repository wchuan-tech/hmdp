package com.xiangli.modules.ai.summary;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.ShopAiSummary;
import com.xiangli.modules.ai.dto.ShopAiSummaryOutput;
import com.xiangli.modules.ai.prompt.AiPromptFactory;
import com.xiangli.modules.content.service.IBlogCommentsService;
import com.xiangli.modules.shop.service.IShopService;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

class AiSummaryServiceTest {

    private final AiSummaryService service = new AiSummaryService(
            mock(AiProperties.class), mock(AiClient.class), mock(IShopService.class),
            mock(IBlogCommentsService.class), mock(StringRedisTemplate.class), new ObjectMapper(),
            new AiPromptFactory());

    @Test
    void maps_structured_output_and_sanitizes_lists() {
        ShopAiSummary summary = service.parseSummary(new ShopAiSummaryOutput(
                "  适合聚餐  ", Arrays.asList(" 环境好 ", " ", null, "价格实惠"), List.of("排队久")), 12);

        assertEquals("适合聚餐", summary.summary());
        assertEquals(List.of("环境好", "价格实惠"), summary.pros());
        assertEquals(List.of("排队久"), summary.cons());
        assertEquals(12, summary.commentCount());
    }

    @Test
    void missing_summary_is_rejected_for_template_fallback() {
        assertNull(service.parseSummary(new ShopAiSummaryOutput(" ", List.of(), List.of()), 2));
        assertNull(service.parseSummary(null, 2));
    }
}
