package com.xiangli.modules.content.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.xiangli.modules.content.dto.CommentDTO;
import com.xiangli.modules.content.entity.Blog;
import com.xiangli.modules.content.entity.BlogComments;

import java.util.List;

/**
 * 探店笔记评论 / 店铺评价统一服务。
 * <p>
 * 店铺评价和笔记评论都存 {@code tb_blog_comments}：
 * {@code shop_id} 表示评价所属店铺，{@code blog_id=0} 表示只针对店铺。
 */
public interface IBlogCommentsService extends IService<BlogComments> {

    /** 查询一篇笔记的评论（keyset 分页：一级评论按 id 递增，回复随父评论一起带出）。 */
    List<CommentDTO> queryByBlogId(Long blogId, Integer size, Long lastId);

    /** 查询一家店铺下的评价（keyset 分页，按 id 倒序）。 */
    List<CommentDTO> queryByShopId(Long shopId, Integer size, Long lastId);

    /** 查询一个用户发过的所有评论（keyset 分页，按 id 倒序）。 */
    List<CommentDTO> queryByUserId(Long userId, Integer size, Long lastId);

    /** 新增笔记评论/回复。 */
    CommentDTO saveComment(Long blogId, String content, Long parentId, Long answerId);

    /** 新增店铺评价；blogId 可为 0（不关联笔记），否则必须是自己在该店发布的笔记。 */
    CommentDTO saveShopComment(Long shopId, Long blogId, String content);

    /** 点赞/取消点赞，返回操作后的状态。 */
    boolean toggleLike(Long commentId);

    /** 当前用户在某家店铺下已发布的笔记。 */
    List<Blog> queryMyBlogsForShop(Long shopId);
}
