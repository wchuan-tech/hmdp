package com.xiangli.modules.ai.draft;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.BlogDraft;
import com.xiangli.modules.ai.dto.BlogDraftOutput;
import com.xiangli.modules.ai.prompt.AiPromptFactory;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.service.IShopService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 探店笔记草稿：调模型并映射结构化输出 → 校验字段 → 失败降级成模板。
 * <p>
 * 行为与拆分前一致：店铺不存在给占位文案、没 Key 用模板、模型不按 JSON 返回时
 * 字段缺失或调用失败时使用模板兜底。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiDraftService {

    private final AiProperties aiProperties;
    private final AiClient aiClient;
    private final IShopService shopService;
    private final AiPromptFactory promptFactory;

    public BlogDraft draftBlog(Long shopId, String keywords, String style) {
        Shop shop = shopId == null ? null : shopService.getById(shopId);
        if (shop == null) {
            return new BlogDraft("探店小记", "这家店暂时还没有开门营业。", true, "店铺不存在，已返回占位文案");
        }
        if (!aiProperties.usable()) {
            return templateDraft(shop, keywords, "未配置 AI Key，已用模板生成");
        }
        try {
            BlogDraftOutput output = aiClient.chatStructured(promptFactory.draftSystem(),
                    promptFactory.buildDraftPrompt(shop, keywords, style), BlogDraftOutput.class);
            BlogDraft parsed = parseDraft(output);
            if (parsed != null) {
                return parsed;
            }
            return templateDraft(shop, keywords, "AI 返回字段不完整，已用模板生成");
        } catch (Exception e) {
            log.warn("AI 生成笔记失败，降级为模板：{}", e.getMessage());
            return templateDraft(shop, keywords, "AI 调用失败，已用模板生成");
        }
    }

    BlogDraft parseDraft(BlogDraftOutput output) {
        if (output == null || StrUtil.isBlank(output.title()) || StrUtil.isBlank(output.content())) {
            return null;
        }
        return new BlogDraft(StrUtil.maxLength(output.title().trim(), 20), output.content().trim(), false, null);
    }

    /** 没有 Key / 调用失败时的模板文案，保证页面始终有东西可填 */
    BlogDraft templateDraft(Shop shop, String keywords, String note) {
        String title = StrUtil.maxLength(shop.getName() + "探店小记", 20);
        StringBuilder sb = new StringBuilder();
        sb.append("在").append(StrUtil.blankToDefault(shop.getArea(), "附近"))
                .append("逛到这家「").append(shop.getName()).append("」");
        if (shop.getAvgPrice() != null) {
            sb.append("，人均大概 ").append(shop.getAvgPrice()).append(" 元");
        }
        if (StrUtil.isNotBlank(shop.getOpenHours())) {
            sb.append("，营业时间是 ").append(shop.getOpenHours());
        }
        sb.append("。");
        if (StrUtil.isNotBlank(keywords)) {
            sb.append("这次想重点看看：").append(keywords).append("。");
        }
        sb.append("整体环境还算舒服，适合和朋友一起坐一坐。");
        return new BlogDraft(title, sb.toString(), true, note);
    }
}
