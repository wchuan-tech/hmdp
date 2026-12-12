package com.xiangli.modules.ai.agent;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.xiangli.modules.content.entity.Blog;
import com.xiangli.modules.content.service.IBlogService;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.service.IShopService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

import cn.hutool.core.util.StrUtil;

/**
 * Agent 可调用的工具集。
 * <p>
 * 每个工具都是「读」操作，只查库、不写库——对话里不应该出现副作用。
 * <p>
 * 用 Spring AI 的 {@code @Tool} 而不是自己解析 JSON：工具的名字、描述、参数结构
 * 由框架生成 schema 交给模型，换模型时不用改注册方式。
 * <p>
 * 命中的店铺实体通过 {@link ToolContext} 传回调用方（而不是返回值），
 * 因为工具返回给模型的是字符串；店铺要用来生成可点击链接，只能走旁路。
 * 用 ToolContext 而不是 ThreadLocal/静态变量：后者在并发和异步下会串数据。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiToolBox {

    /** 调用方往 ToolContext 里放一个 List&lt;Shop&gt; 收集器，工具把命中的店塞进去 */
    public static final String SHOPS_KEY = "shops";

    private static final int LIMIT = 5;

    /** 压测造的假店前缀，检索时排除 */
    private static final String SEED_NAME_PREFIX = "seedshop";

    private final IShopService shopService;
    private final IBlogService blogService;

    @Tool(name = "searchShop", description = "按名称关键词和/或区域搜索店铺，返回最多 5 家店（名称、id、区域、评分、人均）。只返回库里的真实数据。", resultConverter = PlainTextToolResultConverter.class)
    public String searchShop(
            @ToolParam(required = false, description = "店铺名称关键词，例如 火锅、螺蛳粉") String keyword,
            @ToolParam(required = false, description = "区域，例如 临桂、七星、象山") String area,
            ToolContext toolContext) {
        return emit(search(keyword, area), toolContext);
    }

    @Tool(name = "shopDetail", description = "按店铺 id 查详情：评分、人均、地址、评价数、营业时间。", resultConverter = PlainTextToolResultConverter.class)
    public String shopDetail(
            @ToolParam(description = "店铺 id，数字") Long shopId,
            ToolContext toolContext) {
        return emit(detail(shopId), toolContext);
    }

    @Tool(name = "hotBlogs", description = "查当前最热门的探店笔记（标题、点赞数、所属店铺）。", resultConverter = PlainTextToolResultConverter.class)
    public String hotBlogs(ToolContext toolContext) {
        return emit(hotNotes(), toolContext);
    }

    /**
     * 把观察结果返回给模型，同时把命中的店铺交给调用方的收集器。
     * 工具本身不关心链接怎么拼，只保证「实体来自真实查询」。
     */
    private String emit(ToolResult result, ToolContext toolContext) {
        if (toolContext != null && toolContext.getContext() != null) {
            Object collector = toolContext.getContext().get(SHOPS_KEY);
            if (collector instanceof List<?> list) {
                @SuppressWarnings("unchecked")
                List<Shop> shops = (List<Shop>) list;
                shops.addAll(result.shops());
            }
        }
        return result.observation();
    }

    private ToolResult search(String keyword, String area) {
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

    private ToolResult detail(Long shopId) {
        long id = shopId == null ? 0 : shopId;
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

    private ToolResult hotNotes() {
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

    /**
     * 工具执行结果。
     *
     * @param observation 回填给模型的文本
     * @param shops       命中的店铺（用于生成前端可点击链接）
     */
    public record ToolResult(String observation, List<Shop> shops) {
    }
}
