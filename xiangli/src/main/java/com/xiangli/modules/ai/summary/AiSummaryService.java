package com.xiangli.modules.ai.summary;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.ShopAiSummary;
import com.xiangli.modules.ai.dto.ShopAiSummaryOutput;
import com.xiangli.modules.ai.prompt.AiPromptFactory;
import com.xiangli.modules.content.entity.BlogComments;
import com.xiangli.modules.content.service.IBlogCommentsService;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.service.IShopService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 店铺评价摘要：读缓存 → 调模型 → 解析 → 写缓存；任一步失败都退回统计模板。
 * <p>
 * 缓存策略不变：按店缓存 6 小时（{@code xiangli.ai.summary-cache-seconds}），
 * refresh=true 时跳过缓存。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiSummaryService {

    /** 店铺评价摘要缓存 key 前缀 */
    private static final String SUMMARY_KEY = "ai:shop:summary:";

    private final AiProperties aiProperties;
    private final AiClient aiClient;
    private final IShopService shopService;
    private final IBlogCommentsService blogCommentsService;
    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final AiPromptFactory promptFactory;

    public ShopAiSummary summarizeShop(Long shopId, boolean refresh) {
        Shop shop = shopId == null ? null : shopService.getById(shopId);
        if (shop == null) {
            return new ShopAiSummary("店铺不存在", List.of(), List.of(), true, false, 0);
        }
        if (!refresh) {
            ShopAiSummary cached = readCache(shopId);
            if (cached != null) {
                return cached;
            }
        }
        List<BlogComments> comments = loadComments(shopId);
        if (comments.isEmpty()) {
            return new ShopAiSummary("还没有足够的评价可以总结", List.of(), List.of(), true, false, 0);
        }
        if (!aiProperties.usable()) {
            return templateSummary(comments, "未配置 AI Key，已按评价条数统计");
        }
        return callModel(shop, comments);
    }

    /** 取评价：按点赞与时间排序，上限来自配置 */
    List<BlogComments> loadComments(Long shopId) {
        return blogCommentsService.query()
                .eq("shop_id", shopId)
                // 这里刻意不按 status 过滤：本项目历史数据的 status 取值不统一
                // （老评价是 0、造数是 1），按 1 过滤会把真实评价全部滤掉。
                // 真要支持「删除」语义，应该先统一定义 status，再在这里加条件。
                .orderByDesc("liked")
                .orderByDesc("create_time")
                .last("LIMIT " + aiProperties.getCommentLimit())
                .list();
    }

    /** 调模型并解析；格式异常或调用失败都退回统计模板 */
    private ShopAiSummary callModel(Shop shop, List<BlogComments> comments) {
        try {
            ShopAiSummaryOutput output = aiClient.chatStructured(
                    promptFactory.summarySystem(),
                    promptFactory.buildSummaryPrompt(shop, comments, aiProperties.getCommentMaxChars()),
                    ShopAiSummaryOutput.class);
            ShopAiSummary parsed = parseSummary(output, comments.size());
            if (parsed != null) {
                writeCache(shop.getId(), parsed);
                return parsed;
            }
            return templateSummary(comments, "AI 返回格式异常，已按评价条数统计");
        } catch (Exception e) {
            log.warn("AI 总结评价失败，降级为统计：{}", e.getMessage());
            return templateSummary(comments, "AI 调用失败，已按评价条数统计");
        }
    }

    ShopAiSummary parseSummary(ShopAiSummaryOutput output, int commentCount) {
        if (output == null || StrUtil.isBlank(output.summary())) {
            return null;
        }
        return new ShopAiSummary(output.summary().trim(), safeList(output.pros()), safeList(output.cons()),
                false, false, commentCount);
    }

    private static List<String> safeList(List<String> values) {
        return values == null ? List.of() : values.stream().filter(StrUtil::isNotBlank)
                .map(String::trim).limit(3).toList();
    }

    /** 兜底摘要：不编造观点，只给出统计与点赞最高的原文片段 */
    ShopAiSummary templateSummary(List<BlogComments> comments, String note) {
        String summary = "共 " + comments.size() + " 条评价（" + note + "）";
        List<String> pros = comments.stream()
                // 过滤掉「1」「好」这种没有信息量的短评，兜底文案至少要是句人话
                .filter(c -> StrUtil.isNotBlank(c.getContent()) && c.getContent().trim().length() >= 4)
                .limit(2)
                .map(c -> StrUtil.maxLength(c.getContent().trim(), 30))
                .collect(Collectors.toList());
        return new ShopAiSummary(summary, pros, List.of(), true, false, comments.size());
    }

    ShopAiSummary readCache(Long shopId) {
        try {
            String json = stringRedisTemplate.opsForValue().get(SUMMARY_KEY + shopId);
            if (StrUtil.isBlank(json)) {
                return null;
            }
            ShopAiSummary cached = objectMapper.readValue(json, ShopAiSummary.class);
            return new ShopAiSummary(cached.summary(), cached.pros(), cached.cons(),
                    cached.fallback(), true, cached.commentCount());
        } catch (Exception e) {
            log.warn("读取 AI 摘要缓存失败：{}", e.getMessage());
            return null;
        }
    }

    void writeCache(Long shopId, ShopAiSummary summary) {
        try {
            stringRedisTemplate.opsForValue().set(SUMMARY_KEY + shopId,
                    objectMapper.writeValueAsString(summary),
                    aiProperties.getSummaryCacheSeconds(), TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("写入 AI 摘要缓存失败：{}", e.getMessage());
        }
    }
}
