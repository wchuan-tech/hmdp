package com.xiangli.modules.content.controller;

import com.xiangli.modules.shop.entity.Shop;

import cn.hutool.core.util.StrUtil;
import com.xiangli.common.result.Result;
import jakarta.validation.Valid;
import com.xiangli.modules.content.dto.ShopCommentForm;
import com.xiangli.modules.content.service.IBlogCommentsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;

/**
 * 店铺评价接口。
 * <p>
 * 数据统一存 {@code tb_blog_comments}：{@code shop_id} 表示所属店铺，
 * {@code blog_id=0} 表示不关联笔记。查询开放，发表评价/点赞需要登录。
 */
@RestController
@RequestMapping("/shop-comments")
public class ShopCommentController {

    @Resource
    private IBlogCommentsService blogCommentsService;

    /**
     * 店铺评价列表（keyset 分页）。
     *
     * @param size   每页条数，默认 20
     * @param lastId 上一页最后一条的 id，首页不传
     */
    @GetMapping("/of/shop/{shopId}")
    public Result queryByShop(@PathVariable("shopId") Long shopId,
                              @RequestParam(value = "size", defaultValue = "20") Integer size,
                              @RequestParam(value = "lastId", required = false) Long lastId) {
        return Result.ok(blogCommentsService.queryByShopId(shopId, size, lastId));
    }

    /** 当前用户在该店铺下已发布的笔记，供评价选择关联。 */
    @GetMapping("/my-blogs/{shopId}")
    public Result myBlogs(@PathVariable("shopId") Long shopId) {
        return Result.ok(blogCommentsService.queryMyBlogsForShop(shopId));
    }

    @PostMapping
    public Result save(@Valid @RequestBody ShopCommentForm form) {
        try {
            return Result.ok(blogCommentsService.saveShopComment(
                    form.getShopId(), form.getBlogId(), form.getContent()));
        } catch (IllegalArgumentException e) {
            return Result.fail(e.getMessage());
        }
    }

    /** 点赞/取消点赞，返回操作后的状态。 */
    @PutMapping("/like/{id}")
    public Result like(@PathVariable("id") Long commentId) {
        try {
            return Result.ok(blogCommentsService.toggleLike(commentId));
        } catch (IllegalArgumentException e) {
            return Result.fail(e.getMessage());
        }
    }
}
