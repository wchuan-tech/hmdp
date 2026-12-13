package com.xiangli.modules.ai.draft;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.BlogDraft;
import com.xiangli.modules.ai.json.JsonExtractor;
import com.xiangli.modules.ai.prompt.AiPromptFactory;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.service.IShopService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 探店笔记草稿：调模型 → 解析 JSON → 失败降级成模板。
 * <p>
 * 行为与拆分前一致：店铺不存在给占位文案、没 Key 用模板、模型不按 JSON 返回时
 * 用「首行标题 + 其余正文」兜底。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiDraftService {

    private final AiProperties aiProperties;
    private final AiClient aiClient;
    private final IShopService shopService;
    private final AiPromptFactory promptFactory;
    private final JsonExtractor jsonExtractor;

    public BlogDraft draftBlog(Long shopId, String keywords, String style) {
        Shop shop = shopId == null ? null : shopService.getById(shopId);
        if (shop == null) {
            return new BlogDraft("探店小记", "这家店暂时还没有开门营业。", true, "店铺不存在，已返回占位文案");
        }
        if (!aiProperties.usable()) {
            return templateDraft(shop, keywords, "未配置 AI Key，已用模板生成");
        }
        try {
            String answer = aiClient.chat(promptFactory.draftSystem(),
                    promptFactory.buildDraftPrompt(shop, keywords, style));
            BlogDraft parsed = parseDraft(answer);
            if (parsed != null) {
                return parsed;
            }
            // 模型没按 JSON 返回：第一行当标题，剩下的当正文
            String[] lines = answer.split("\\R", 2);
            String title = StrUtil.blankToDefault(lines[0].trim(), shop.getName() + "探店");
            String content = lines.length > 1 ? lines[1].trim() : answer.trim();
            return new BlogDraft(StrUtil.maxLength(title, 20), content, true, "AI 未按 JSON 返回，已降级解析");
        } catch (Exception e) {
            log.warn("AI 生成笔记失败，降级为模板：{}", e.getMessage());
            return templateDraft(shop, keywords, "AI 调用失败，已用模板生成");
        }
    }

    BlogDraft parseDraft(String answer) {
        JsonNode root = jsonExtractor.tryParse(answer);
        if (root == null) {
            return null;
        }
        String title = root.path("title").asText("").trim();
        String content = root.path("content").asText("").trim();
        if (title.isEmpty() || content.isEmpty()) {
            return null;
        }
        return new BlogDraft(StrUtil.maxLength(title, 20), content, false, null);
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
