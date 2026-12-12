package com.xiangli.modules.content.controller;

import com.xiangli.common.interceptor.LoginInterceptor;
import com.xiangli.modules.content.entity.Blog;
import com.xiangli.modules.user.entity.User;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.content.dto.CommentForm;
import com.xiangli.common.result.Result;
import jakarta.validation.Valid;
import com.xiangli.modules.content.service.IBlogCommentsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;

/**
 * 笔记评论接口。
 * <p>
 * 查询开放；新增评论需要登录（由 LoginInterceptor 拦截）。
 */
@RestController
@RequestMapping("/blog-comments")
public class BlogCommentsController {

    @Resource
    private IBlogCommentsService blogCommentsService;

    /**
     * 查询一篇笔记的评论（keyset 分页，一级评论下带回复）。
     *
     * @param size   每页条数，默认 20
     * @param lastId 上一页最后一条一级评论的 id，首页不传
     */
    @GetMapping("/of/blog/{blogId}")
    public Result queryByBlog(@PathVariable("blogId") Long blogId,
                              @RequestParam(value = "size", defaultValue = "20") Integer size,
                              @RequestParam(value = "lastId", required = false) Long lastId) {
        return Result.ok(blogCommentsService.queryByBlogId(blogId, size, lastId));
    }

    /**
     * 查询某个用户发过的评论（keyset 分页），用于个人主页。
     */
    @GetMapping("/of/user/{userId}")
    public Result queryByUser(@PathVariable("userId") Long userId,
                              @RequestParam(value = "size", defaultValue = "20") Integer size,
                              @RequestParam(value = "lastId", required = false) Long lastId) {
        return Result.ok(blogCommentsService.queryByUserId(userId, size, lastId));
    }

    /**
     * 新增评论或回复。
     */
    @PostMapping
    public Result save(@Valid @RequestBody CommentForm form) {
        try {
            return Result.ok(blogCommentsService.saveComment(
                    form.getBlogId(),
                    form.getContent(),
                    form.getParentId(),
                    form.getAnswerId()));
        } catch (IllegalArgumentException e) {
            return Result.fail(e.getMessage());
        }
    }
}
