package com.xiangli.modules.content.service.impl;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.xiangli.modules.content.dto.CommentDTO;
import com.xiangli.modules.user.dto.UserDTO;
import com.xiangli.modules.content.entity.Blog;
import com.xiangli.modules.content.entity.BlogCommentLike;
import com.xiangli.modules.content.entity.BlogComments;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.user.entity.User;
import com.xiangli.modules.content.mapper.BlogCommentLikeMapper;
import com.xiangli.modules.content.mapper.BlogCommentsMapper;
import com.xiangli.modules.content.service.IBlogCommentsService;
import com.xiangli.modules.content.service.IBlogService;
import com.xiangli.modules.shop.service.IShopService;
import com.xiangli.modules.user.service.IUserService;
import com.xiangli.common.context.UserHolder;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 笔记评论 / 店铺评价统一服务。
 * <p>
 * 两者都落 {@code tb_blog_comments}：店铺评价的 {@code shop_id} 指向店铺，
 * {@code blog_id=0} 表示不关联具体笔记；笔记评论也会记录所属店铺，
 * 因此同一条评论既能出现在店铺页，也能出现在用户个人主页。
 */
@Service
public class BlogCommentsServiceImpl extends ServiceImpl<BlogCommentsMapper, BlogComments>
        implements IBlogCommentsService {

    @Resource
    private IUserService userService;

    @Resource
    private IBlogService blogService;

    @Resource
    private IShopService shopService;

    @Resource
    private BlogCommentLikeMapper blogCommentLikeMapper;

    /** 评论列表单页默认/上限，防止前端传大 size 一次拉全表 */
    private static final int COMMENT_PAGE_SIZE = 20;
    private static final int COMMENT_MAX_SIZE = 100;

    private static int clampSize(Integer size) {
        if (size == null || size <= 0) {
            return COMMENT_PAGE_SIZE;
        }
        return Math.min(size, COMMENT_MAX_SIZE);
    }

    @Override
    public List<CommentDTO> queryByBlogId(Long blogId, Integer size, Long lastId) {
        // 先按 id 游标分页取「一级评论」，再把这一页的回复一次性带出来，
        // 否则一页 20 条可能全是某条热评的回复。
        //
        // 用 id 倒序（最新在前）：分页后新评论必须出现在第一页，否则用户发完评论
        // 要一直翻到最后一页才能看到自己的留言。
        List<BlogComments> roots = query()
                .eq("blog_id", blogId)
                .eq("status", false)
                .eq("parent_id", 0)
                .lt(lastId != null, "id", lastId)
                .orderByDesc("id")
                .last("LIMIT " + clampSize(size))
                .list();
        if (roots.isEmpty()) {
            return Collections.emptyList();
        }

        List<Long> rootIds = roots.stream().map(BlogComments::getId).collect(Collectors.toList());
        List<BlogComments> replies = query()
                .eq("blog_id", blogId)
                .eq("status", false)
                .in("parent_id", rootIds)
                .orderByAsc("create_time")
                .orderByAsc("id")
                .list();

        List<BlogComments> all = new ArrayList<>(roots.size() + replies.size());
        all.addAll(roots);
        all.addAll(replies);
        return enrich(all, true);
    }

    @Override
    public List<CommentDTO> queryByShopId(Long shopId, Integer size, Long lastId) {
        List<BlogComments> comments = query()
                .eq("shop_id", shopId)
                .eq("status", false)
                .lt(lastId != null, "id", lastId)
                .orderByDesc("id")
                .last("LIMIT " + clampSize(size))
                .list();
        return enrich(comments, false);
    }

    @Override
    public List<CommentDTO> queryByUserId(Long userId, Integer size, Long lastId) {
        List<BlogComments> comments = query()
                .eq("user_id", userId)
                .eq("status", false)
                .lt(lastId != null, "id", lastId)
                .orderByDesc("id")
                .last("LIMIT " + clampSize(size))
                .list();
        return enrich(comments, false);
    }

    @Override
    @Transactional
    public CommentDTO saveComment(Long blogId, String content, Long parentId, Long answerId) {
        UserDTO current = UserHolder.getUser();
        if (current == null) {
            throw new IllegalArgumentException("请先登录");
        }
        Blog blog = blogService.getById(blogId);
        if (blog == null) {
            throw new IllegalArgumentException("笔记不存在");
        }
        String text = checkContent(content);

        long rootId = 0L;
        long replyToId = 0L;
        if (parentId != null && parentId > 0) {
            BlogComments parent = getById(parentId);
            if (parent == null || !blogId.equals(parent.getBlogId())) {
                throw new IllegalArgumentException("回复的评论不存在");
            }
            rootId = parent.getParentId() == null || parent.getParentId() == 0
                    ? parent.getId()
                    : parent.getParentId();
            replyToId = answerId != null && answerId > 0 ? answerId : parent.getId();
            BlogComments answered = getById(replyToId);
            if (answered == null || !blogId.equals(answered.getBlogId())) {
                replyToId = parent.getId();
            }
        }

        BlogComments comment = new BlogComments();
        comment.setUserId(current.getId());
        comment.setBlogId(blogId);
        comment.setShopId(blog.getShopId());
        comment.setParentId(rootId);
        comment.setAnswerId(replyToId);
        comment.setContent(text);
        comment.setLiked(0);
        comment.setStatus(false);
        comment.setCreateTime(LocalDateTime.now());
        comment.setUpdateTime(LocalDateTime.now());
        if (!save(comment)) {
            throw new IllegalStateException("评论失败");
        }
        blogService.update()
                .setSql("comments = IFNULL(comments, 0) + 1")
                .eq("id", blogId)
                .update();
        if (blog.getShopId() != null) {
            shopService.update()
                    .setSql("comments = IFNULL(comments, 0) + 1")
                    .eq("id", blog.getShopId())
                    .update();
        }
        return enrichOne(comment);
    }

    @Override
    @Transactional
    public CommentDTO saveShopComment(Long shopId, Long blogId, String content) {
        UserDTO current = UserHolder.getUser();
        if (current == null) {
            throw new IllegalArgumentException("请先登录");
        }
        Shop shop = shopService.getById(shopId);
        if (shop == null) {
            throw new IllegalArgumentException("店铺不存在");
        }
        String text = checkContent(content);

        long linkedBlogId = 0L;
        if (blogId != null && blogId > 0) {
            Blog blog = blogService.getById(blogId);
            if (blog == null) {
                throw new IllegalArgumentException("关联的笔记不存在");
            }
            if (!shopId.equals(blog.getShopId())) {
                throw new IllegalArgumentException("只能关联该店铺下的笔记");
            }
            if (!current.getId().equals(blog.getUserId())) {
                throw new IllegalArgumentException("只能关联自己的笔记");
            }
            linkedBlogId = blogId;
        }

        BlogComments comment = new BlogComments();
        comment.setUserId(current.getId());
        comment.setBlogId(linkedBlogId);
        comment.setShopId(shopId);
        comment.setParentId(0L);
        comment.setAnswerId(0L);
        comment.setContent(text);
        comment.setLiked(0);
        comment.setStatus(false);
        comment.setCreateTime(LocalDateTime.now());
        comment.setUpdateTime(LocalDateTime.now());
        if (!save(comment)) {
            throw new IllegalStateException("评价失败");
        }
        shopService.update()
                .setSql("comments = IFNULL(comments, 0) + 1")
                .eq("id", shopId)
                .update();
        return enrichOne(comment);
    }

    @Override
    @Transactional
    public boolean toggleLike(Long commentId) {
        UserDTO current = UserHolder.getUser();
        if (current == null) {
            throw new IllegalArgumentException("请先登录");
        }
        BlogComments comment = getById(commentId);
        if (comment == null || Boolean.TRUE.equals(comment.getStatus())) {
            throw new IllegalArgumentException("评论不存在");
        }

        BlogCommentLike existing = blogCommentLikeMapper.selectOne(
                new LambdaQueryWrapper<BlogCommentLike>()
                        .eq(BlogCommentLike::getCommentId, commentId)
                        .eq(BlogCommentLike::getUserId, current.getId()));
        if (existing != null) {
            blogCommentLikeMapper.deleteById(existing.getId());
            update().setSql("liked = GREATEST(IFNULL(liked, 0) - 1, 0)")
                    .eq("id", commentId).update();
            return false;
        }

        BlogCommentLike like = new BlogCommentLike();
        like.setCommentId(commentId);
        like.setUserId(current.getId());
        try {
            blogCommentLikeMapper.insert(like);
        } catch (DuplicateKeyException e) {
            return true;
        }
        update().setSql("liked = IFNULL(liked, 0) + 1").eq("id", commentId).update();
        return true;
    }

    @Override
    public List<Blog> queryMyBlogsForShop(Long shopId) {
        UserDTO current = UserHolder.getUser();
        if (current == null) {
            throw new IllegalArgumentException("请先登录");
        }
        return blogService.query()
                .eq("shop_id", shopId)
                .eq("user_id", current.getId())
                .orderByDesc("create_time")
                .list();
    }

    private String checkContent(String content) {
        String text = StrUtil.trim(content);
        if (StrUtil.isBlank(text)) {
            throw new IllegalArgumentException("评论内容不能为空");
        }
        if (text.length() > 255) {
            throw new IllegalArgumentException("评论不能超过 255 个字符");
        }
        return text;
    }

    private CommentDTO enrichOne(BlogComments comment) {
        List<CommentDTO> list = enrich(Collections.singletonList(comment), false);
        return list.isEmpty() ? null : list.get(0);
    }

    private List<CommentDTO> enrich(List<BlogComments> comments, boolean groupReplies) {
        if (comments == null || comments.isEmpty()) {
            return Collections.emptyList();
        }

        Set<Long> userIds = comments.stream()
                .map(BlogComments::getUserId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, User> userMap = userIds.isEmpty()
                ? Collections.emptyMap()
                : userService.listByIds(userIds).stream()
                        .collect(Collectors.toMap(User::getId, user -> user));

        Set<Long> blogIds = comments.stream()
                .map(BlogComments::getBlogId)
                .filter(id -> id != null && id > 0)
                .collect(Collectors.toSet());
        Map<Long, Blog> blogMap = blogIds.isEmpty()
                ? Collections.emptyMap()
                : blogService.listByIds(blogIds).stream()
                        .collect(Collectors.toMap(Blog::getId, blog -> blog));

        // 老数据可能只填了 blog_id，从笔记反推店铺
        for (BlogComments comment : comments) {
            if (comment.getShopId() == null && comment.getBlogId() != null) {
                Blog blog = blogMap.get(comment.getBlogId());
                if (blog != null) {
                    comment.setShopId(blog.getShopId());
                }
            }
        }
        Set<Long> shopIds = comments.stream()
                .map(BlogComments::getShopId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, Shop> shopMap = shopIds.isEmpty()
                ? Collections.emptyMap()
                : shopService.listByIds(shopIds).stream()
                        .collect(Collectors.toMap(Shop::getId, shop -> shop));

        UserDTO current = UserHolder.getUser();
        Set<Long> likedIds = Collections.emptySet();
        if (current != null) {
            List<Long> commentIds = comments.stream().map(BlogComments::getId).collect(Collectors.toList());
            likedIds = blogCommentLikeMapper.selectList(new LambdaQueryWrapper<BlogCommentLike>()
                            .eq(BlogCommentLike::getUserId, current.getId())
                            .in(BlogCommentLike::getCommentId, commentIds))
                    .stream()
                    .map(BlogCommentLike::getCommentId)
                    .collect(Collectors.toSet());
        }

        Map<Long, CommentDTO> dtoMap = new LinkedHashMap<>(comments.size());
        for (BlogComments comment : comments) {
            dtoMap.put(comment.getId(), toDTO(comment, userMap, blogMap, shopMap, likedIds));
        }
        if (!groupReplies) {
            return new ArrayList<>(dtoMap.values());
        }

        List<CommentDTO> roots = new ArrayList<>();
        for (BlogComments comment : comments) {
            CommentDTO dto = dtoMap.get(comment.getId());
            Long parentId = comment.getParentId();
            if (parentId == null || parentId == 0) {
                roots.add(dto);
                continue;
            }
            CommentDTO parent = dtoMap.get(parentId);
            if (parent == null) {
                roots.add(dto);
                continue;
            }
            CommentDTO answered = comment.getAnswerId() == null ? null : dtoMap.get(comment.getAnswerId());
            if (answered != null) {
                dto.setAnswerName(answered.getNickName());
            }
            parent.getReplies().add(dto);
        }
        return roots;
    }

    private CommentDTO toDTO(BlogComments comment,
                             Map<Long, User> userMap,
                             Map<Long, Blog> blogMap,
                             Map<Long, Shop> shopMap,
                             Set<Long> likedIds) {
        CommentDTO dto = new CommentDTO();
        dto.setId(comment.getId());
        dto.setUserId(comment.getUserId());
        dto.setBlogId(comment.getBlogId());
        dto.setShopId(comment.getShopId());
        dto.setParentId(comment.getParentId());
        dto.setAnswerId(comment.getAnswerId());
        dto.setContent(comment.getContent());
        dto.setLiked(comment.getLiked() == null ? 0 : comment.getLiked());
        dto.setIsLiked(likedIds.contains(comment.getId()));
        dto.setCreateTime(comment.getCreateTime());
        User user = userMap.get(comment.getUserId());
        if (user != null) {
            dto.setNickName(user.getNickName());
            dto.setIcon(user.getIcon());
        }
        Blog blog = comment.getBlogId() == null ? null : blogMap.get(comment.getBlogId());
        if (blog != null) {
            dto.setBlogTitle(blog.getTitle());
        }
        Shop shop = comment.getShopId() == null ? null : shopMap.get(comment.getShopId());
        if (shop != null) {
            dto.setShopName(shop.getName());
        }
        return dto;
    }
}
