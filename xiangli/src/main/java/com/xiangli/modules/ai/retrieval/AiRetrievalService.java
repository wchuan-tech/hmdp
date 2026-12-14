package com.xiangli.modules.ai.retrieval;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.embedding.ShopVectorIndexer;
import com.xiangli.modules.ai.shop.ShopSearchQuery;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.service.IShopService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 关键词检索与「区域 + 品类」抽取。
 * <p>
 * 从 {@code AiServiceImpl} 抽出来，规则与关键词表原样保留：
 * 检索时排除压测造的 {@code seedshop*}、细分品类没同名店时退回大类并标注「不是同类」、
 * 命中不足 3 家才做一次语义补位。
 */
@Component
@RequiredArgsConstructor
public class AiRetrievalService {

    /** 检索最多返回几家，太多会挤占上下文 */
    public static final int SEARCH_LIMIT = ShopSearchQuery.LIMIT;

    /** 抽取「区域 + 品类」时回看几条用户发言，用于承接上一轮的话题 */
    private static final int CONTEXT_WINDOW = 3;

    /** 问题里出现的行政区关键词，命中后用 area LIKE 过滤 */
    private static final List<String> AREA_WORDS = List.of(
            "临桂", "象山", "秀峰", "叠彩", "七星", "雁山", "阳朔", "灵川", "全州", "兴安", "荔浦", "平乐");

    /** 问题里出现的品类/菜品关键词，命中后用 name LIKE 过滤 */
    private static final List<String> KEYWORD_WORDS = List.of(
            "火锅", "烧烤", "咖啡", "奶茶", "日料", "西餐", "海鲜", "自助", "米粉", "螺蛳粉",
            "甜品", "KTV", "酒吧", "健身", "美发", "美甲", "足疗", "按摩", "亲子", "轰趴", "SPA");

    /** 品类词 -> tb_shop_type.id；命中后既按名字查也按分类查 */
    private static final Map<String, Long> TYPE_WORDS = Map.of(
            "ktv", 2L, "酒吧", 8L, "健身", 4L, "美发", 3L, "美甲", 10L,
            "足疗", 5L, "按摩", 5L, "spa", 6L, "亲子", 7L, "轰趴", 9L);

    /**
     * 属于「美食」大类、但库里可能没有同名店的细分品类。
     * <p>
     * 用户问「火锅店」时，库里只有湘菜、螺蛳粉、快餐这些——直接回「没查到」体验很差，
     * 退一步给同属美食类的高分店，并明确告知「这些不是火锅店」。
     */
    private static final List<String> FOOD_GENRE_WORDS = List.of(
            "火锅", "串串", "冒菜", "烧烤", "川菜", "湘菜", "粤菜", "烤鱼", "小龙虾",
            "日料", "西餐", "海鲜", "自助", "米粉", "螺蛳粉", "甜品", "咖啡", "奶茶");

    private final IShopService shopService;
    private final ShopVectorIndexer shopVectorIndexer;

    /** 单店问答不推荐其他店。没有明确关键词时，仍可用原问题做语义检索。 */
    public Result retrieve(List<ChatMessage> history, String query, Long shopId) {
        if (shopId != null) {
            return new Result(List.of(), false, null);
        }
        Extracted terms = extract(history);
        boolean searched = terms.area() != null || terms.keyword() != null;
        List<Shop> shops = searched ? searchShops(terms.area(), terms.keyword()) : List.of();
        String note = null;
        if (shops.isEmpty() && terms.keyword() != null) {
            Long typeId = fallbackType(terms.keyword());
            if (typeId != null) {
                shops = shopService.list(ShopSearchQuery.ranked(terms.area()).eq("type_id", typeId));
                if (!shops.isEmpty()) {
                    note = fallbackNote(terms.keyword(), typeId);
                }
            }
        }
        return new Result(mergeSemantic(shops, query), searched, note);
    }

    /** searched 只表示是否执行过关键词查询，语义补位不改变此标记。 */
    public record Result(List<Shop> shops, boolean searched, String fallbackNote) {}

    /** 从最近几条用户发言中提取区域和品类。 */
    public Extracted extract(List<ChatMessage> history) {
        String area = null;
        String keyword = null;
        int used = 0;
        for (int i = history.size() - 1; i >= 0 && used < CONTEXT_WINDOW; i--) {
            if (!"user".equals(history.get(i).role())) {
                continue;
            }
            used++;
            String text = history.get(i).content();
            if (area == null) {
                area = firstHit(text, AREA_WORDS);
            }
            if (keyword == null) {
                keyword = firstHit(text, KEYWORD_WORDS);
            }
        }
        return new Extracted(area, keyword);
    }

    /**
     * 按「区域 + 品类」做一次简单检索。
     * <p>
     * 没用向量检索：本地生活的问题基本都带这两个要素，SQL 过滤足够且可控、可解释。
     * 没有区域或品类时跳过 SQL 查询。
     */
    private List<Shop> searchShops(String area, String keyword) {
        QueryWrapper<Shop> wrapper = ShopSearchQuery.ranked(area);
        if (keyword != null) {
            Long typeId = TYPE_WORDS.get(keyword.toLowerCase());
            if (typeId != null) {
                wrapper.and(w -> w.like("name", keyword).or().eq("type_id", typeId));
            } else {
                wrapper.like("name", keyword);
            }
        }
        return shopService.list(wrapper);
    }

    private static Long fallbackType(String keyword) {
        String key = keyword.toLowerCase();
        return FOOD_GENRE_WORDS.contains(key) ? Long.valueOf(1L) : TYPE_WORDS.get(key);
    }

    private static String fallbackNote(String keyword, long typeId) {
        return "库里没有名字含「" + keyword + "」的店，下面是同属「"
                + (typeId == 1L ? "美食" : "该品类") + "」的高分店，回答时必须说明它们不是"
                + keyword + "店";
    }

    /**
     * 关键词结果不足时，用向量检索补位。
     * <p>
     * 三条边界：命中 ≥ 3 家不走向量（省一次 embedding）；不在看单店时才算
     * （正在看某家店的问题不需要推荐别的店）；结果按 shopId 去重，总数仍限 5 家。
     * 向量检索内部已做超时与降级，这里拿到空列表就原样返回。
     */
    private List<Shop> mergeSemantic(List<Shop> related, String query) {
        if (related.size() >= 3 || StrUtil.isBlank(query)) {
            return related;
        }
        List<Shop> semantic = shopVectorIndexer.lookup(query, SEARCH_LIMIT);
        if (semantic.isEmpty()) {
            return related;
        }
        List<Shop> merged = new ArrayList<>(related);
        for (Shop shop : semantic) {
            if (merged.size() >= SEARCH_LIMIT) {
                break;
            }
            if (merged.stream().noneMatch(item -> item.getId().equals(shop.getId()))) {
                merged.add(shop);
            }
        }
        return merged;
    }

    /** 在问题里找第一个命中的词（忽略大小写） */
    public static String firstHit(String text, List<String> words) {
        if (StrUtil.isBlank(text)) {
            return null;
        }
        String lower = text.toLowerCase();
        for (String word : words) {
            if (lower.contains(word.toLowerCase())) {
                return word;
            }
        }
        return null;
    }

    /** 一次抽取的结果 */
    public record Extracted(String area, String keyword) {
    }
}
