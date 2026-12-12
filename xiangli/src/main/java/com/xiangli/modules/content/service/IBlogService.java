package com.xiangli.modules.content.service;

import com.xiangli.common.result.Result;
import com.xiangli.modules.content.entity.Blog;
import com.baomidou.mybatisplus.extension.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IBlogService extends IService<Blog> {

    /** 热门笔记（keyset 分页：按 liked desc, id desc，首页两个游标都传 null） */
    Result queryHotBlog(Integer size, Long lastLiked, Long lastId);

    Result queryBlogById(Long id);

    Result likeBlog(Long id);

    Result queryBlogLikes(Long id);

    Result saveBlog(Blog blog);

    Result queryBlogOfFollow(Long max, Integer offset);
}
