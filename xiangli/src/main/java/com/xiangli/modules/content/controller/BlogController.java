package com.xiangli.modules.content.controller;

import com.xiangli.modules.social.entity.Follow;


import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xiangli.common.result.Result;
import com.xiangli.modules.user.dto.UserDTO;
import com.xiangli.modules.content.entity.Blog;
import com.xiangli.modules.user.entity.User;
import com.xiangli.modules.content.service.IBlogService;
import com.xiangli.modules.user.service.IUserService;
import com.xiangli.common.constant.SystemConstants;
import com.xiangli.common.context.UserHolder;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;
import java.util.List;

/**
 * <p>
 * 前端控制器
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@RestController
@RequestMapping("/blog")
public class BlogController {

    @Resource
    private IBlogService blogService;


    @PostMapping
    public Result saveBlog(@RequestBody Blog blog) {
        return blogService.saveBlog(blog);
    }

    @PutMapping("/like/{id}")
    public Result likeBlog(@PathVariable("id") Long id) {
        return blogService.likeBlog(id);
    }

    @GetMapping("/of/me")
    public Result queryMyBlog(@RequestParam(value = "size", defaultValue = "10") Integer size,
                              @RequestParam(value = "lastId", required = false) Long lastId) {
        // keyset 分页：按 id 递增游标，不再用 OFFSET
        UserDTO user = UserHolder.getUser();
        List<Blog> records = blogService.query()
                .eq("user_id", user.getId())
                .gt(lastId != null, "id", lastId)
                .orderByAsc("id")
                .last("LIMIT " + clamp(size))
                .list();
        return Result.ok(records);
    }

    @GetMapping("/hot")
    public Result queryHotBlog(@RequestParam(value = "size", defaultValue = "10") Integer size,
                               @RequestParam(value = "lastLiked", required = false) Long lastLiked,
                               @RequestParam(value = "lastId", required = false) Long lastId) {
        return blogService.queryHotBlog(size, lastLiked, lastId);
    }

    @GetMapping("/{id}")
    public Result queryBlogById(@PathVariable("id") Long id) {
        return blogService.queryBlogById(id);
    }

    @GetMapping("/likes/{id}")
    public Result queryBlogLikes(@PathVariable("id") Long id) {
        return blogService.queryBlogLikes(id);
    }

    @GetMapping("/of/user")
    public Result queryBlogByUserId(
            @RequestParam("id") Long id,
            @RequestParam(value = "size", defaultValue = "10") Integer size,
            @RequestParam(value = "lastId", required = false) Long lastId) {
        List<Blog> records = blogService.query()
                .eq("user_id", id)
                .gt(lastId != null, "id", lastId)
                .orderByAsc("id")
                .last("LIMIT " + clamp(size))
                .list();
        return Result.ok(records);
    }

    /** 单页上限，防止前端传 size=100000 把全表拉回来 */
    private static int clamp(Integer size) {
        if (size == null || size <= 0) {
            return SystemConstants.MAX_PAGE_SIZE;
        }
        return Math.min(size, SystemConstants.MAX_PAGE_SIZE);
    }

    @GetMapping("/of/follow")
    public Result queryBlogOfFollow(
            @RequestParam("lastId") Long max, @RequestParam(value = "offset", defaultValue = "0") Integer  offset){
        return blogService.queryBlogOfFollow(max, offset);
    }
}
