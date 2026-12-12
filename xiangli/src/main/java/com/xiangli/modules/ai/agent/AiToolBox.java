package com.xiangli.modules.ai.agent;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.xiangli.modules.content.entity.Blog;
import com.xiangli.modules.content.service.IBlogService;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.service.IShopService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

import cn.hutool.core.util.StrUtil;

/**
 * Agent 可调用的工具集。
 * <p>
 * 每个工具都是「读」操作，只查库、不写库——对话里不应该出现副作用。
 * 返回值同时给两样东西：
 * <ul>
 *   <li>{@code observation}：喂回模型的一段紧凑文本；</li>
 *   <li>{@code shops}：命中的店铺实体，调用方据此生成可点击链接。</li>
 * </ul>
 * 这样「给模型看的内容」和「给用户的链接」都来自同一批真实记录，不会出现模型编的店名。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiToolBox {

    private static final int LIMIT = 5;

    /** 压测造的假店前缀，检索时排除 */
    private static final String SEED_NAME_PREFIX = "seedshop";

    private final IShopService shopService;
    private final IBlogService blogService;

    /** 给模型看的工具说明 */
    public String describe() {
        return """
                - searchShop  {"keyword":"火锅","area":"临桂"}  按名称/区域搜店铺，返回最多 5 家（评分、人均、地址）
                - shopDetail  {"shopId":12}                     查某家店的详情
                - hotBlogs    {}                                查当前热门笔记（标题、点赞数、所属店铺）
                """;
    }

    /**
     * 执行一次工具调用。
     *
     * @param action 工具名
     * @param args   参数（可能为空节点）
     */
    public ToolResult call(String action, JsonNode args) {
        String name = StrUtil.blankToDefault(action, "").trim();
        try {
            return switch (name) {
                case "searchShop" -> searchShop(text(args, "keyword"), text(args, "area"));
                case "shopDetail" -> shopDetail(args);
                case "hotBlogs" -> hotBlogs();
                default -> new ToolResult("未知工具：" + name + "，可用工具见说明。", List.of());
            };
        } catch (Exception e) {
            log.warn("工具 {} 执行失败: {}", name, e.getMessage());
            return new ToolResult("工具 " + name + " 执行失败：" + e.getMessage(), List.of());
        }
    }

    private ToolResult searchShop(String keyword, String area) {
        QueryWrapper<Shop> wrapper = new QueryWrapper<>();
        wrapper.notLike("name", SEED_NAME_PREFIX);
        if (StrUtil.isNotBlank(area)) {
            wrapper.like("area", area);
        }
        if (StrUtil.isNotBlank(keyword)) {
            wrapper.like("name", keyword);
        }
        wrapper.orderByDesc("score").orderByDesc("comments").last("LIMIT " + LIMIT);
        List<Shop> shops = shopService.list(wrapper);

        // 名称里没有时退一步：只按区域给高分店，并在观察里说明，避免模型误以为同名
        if (shops.isEmpty() && StrUtil.isNotBlank(keyword)) {
            QueryWrapper<Shop> fallback = new QueryWrapper<>();
            fallback.notLike("name", SEED_NAME_PREFIX);
            if (StrUtil.isNotBlank(area)) {
                fallback.like("area", area);
            }
            fallback.orderByDesc("score").orderByDesc("comments").last("LIMIT " + LIMIT);
            shops = shopService.list(fallback);
            if (!shops.isEmpty()) {
                return new ToolResult("名称里没有含「" + keyword + "」的店，下面是该区域评分较高的店（不是同类）:\n"
                        + render(shops), shops);
            }
        }
        if (shops.isEmpty()) {
            return new ToolResult("没有查到符合条件的店铺。", List.of());
        }
        return new ToolResult("查到 " + shops.size() + " 家店:\n" + render(shops), shops);
    }

    private ToolResult shopDetail(JsonNode args) {
        long id = args == null ? 0 : args.path("shopId").asLong(0);
        if (id <= 0) {
            return new ToolResult("缺少参数 shopId。", List.of());
        }
        Shop shop = shopService.getById(id);
        if (shop == null) {
            return new ToolResult("店铺 " + id + " 不存在。", List.of());
        }
        String text = String.format("%s｜%s｜评分 %.1f｜人均 %s 元｜%s｜%s 条评价｜营业时间 %s",
                shop.getName(),
                StrUtil.blankToDefault(shop.getArea(), "商圈未知"),
                shop.getScore() == null ? 0 : shop.getScore() / 10.0,
                shop.getAvgPrice() == null ? "未知" : shop.getAvgPrice(),
                StrUtil.blankToDefault(shop.getAddress(), "地址未知"),
                shop.getComments() == null ? 0 : shop.getComments(),
                StrUtil.blankToDefault(shop.getOpenHours(), "未知"));
        return new ToolResult(text, List.of(shop));
    }

    private ToolResult hotBlogs() {
        QueryWrapper<Blog> wrapper = new QueryWrapper<>();
        // 排除压测造的数据：造数笔记的标题里带 seedblog / seedshop / 造数
        wrapper.notLike("title", "seed");
        wrapper.notLike("title", "造数");
        wrapper.orderByDesc("liked").last("LIMIT " + LIMIT);
        List<Blog> blogs = blogService.list(wrapper);
        if (blogs.isEmpty()) {
            return new ToolResult("暂时没有热门笔记。", List.of());
        }
        List<Shop> shops = new ArrayList<>();
        StringBuilder sb = new StringBuilder("热门笔记:\n");
        for (Blog blog : blogs) {
            Shop shop = blog.getShopId() == null ? null : shopService.getById(blog.getShopId());
            if (shop != null && shops.stream().noneMatch(s -> s.getId().equals(shop.getId()))) {
                shops.add(shop);
            }
            sb.append("- 《").append(StrUtil.blankToDefault(blog.getTitle(), "无标题"))
                    .append("》 点赞 ").append(blog.getLiked() == null ? 0 : blog.getLiked())
                    .append(shop == null ? "" : "，店铺：" + shop.getName())
                    .append("\n");
        }
        return new ToolResult(sb.toString(), shops);
    }

    private static String render(List<Shop> shops) {
        StringBuilder sb = new StringBuilder();
        for (Shop shop : shops) {
            sb.append("- ").append(shop.getName())
                    .append("｜id ").append(shop.getId())
                    .append("｜").append(StrUtil.blankToDefault(shop.getArea(), "商圈未知"))
                    .append("｜评分 ").append(shop.getScore() == null ? "未知" : String.format("%.1f", shop.getScore() / 10.0))
                    .append("｜人均 ").append(shop.getAvgPrice() == null ? "未知" : shop.getAvgPrice() + " 元")
                    .append("\n");
        }
        return sb.toString();
    }

    private static String text(JsonNode args, String field) {
        if (args == null || args.isNull()) {
            return null;
        }
        String value = args.path(field).asText(null);
        return StrUtil.isBlank(value) ? null : value.trim();
    }

    /**
     * 工具执行结果。
     *
     * @param observation 回填给模型的文本
     * @param shops       命中的店铺（用于生成前端可点击链接）
     */
    public record ToolResult(String observation, List<Shop> shops) {
    }
}
