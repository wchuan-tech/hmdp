package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.dto.ScrollResult;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Blog;
import com.hmdp.entity.Follow;
import com.hmdp.entity.User;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.service.IBlogService;
import com.hmdp.service.IFollowService;
import com.hmdp.service.IUserService;
import com.hmdp.utils.SystemConstants;
import com.hmdp.utils.UserHolder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.hmdp.utils.RedisConstants.BLOG_LIKED_KEY;
import static com.hmdp.utils.RedisConstants.FEED_KEY;

/**
 * 探店笔记服务实现。
 * <p>
 * 三个和 Redis 结构相关的设计：
 * <ul>
 *   <li>点赞：{@code blog:liked:{blogId}} 用 ZSet，成员是用户 id，score 是点赞时间，
 *       既做去重又能按时间取「最近点赞的前 N 人」；</li>
 *   <li>关注推送：发笔记时把 id 推进每个粉丝的收件箱 {@code feed:{userId}}（推模式），
 *       粉丝刷 Feed 只读自己的收件箱，不用每次聚合；</li>
 *   <li>滚动分页：收件箱按 score 倒序取，翻页时把上一页最后一条的 score 当作下次的 max。</li>
 * </ul>
 */
@Service
public class BlogServiceImpl extends ServiceImpl<BlogMapper, Blog> implements IBlogService {

    /** 滚动分页时，一次最多返回的笔记条数 */
    private static final int FEED_PAGE_SIZE = 2;

    @Resource
    private IUserService userService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private IFollowService followService;

    @Override
    public Result queryHotBlog(Integer current) {
        Page<Blog> page = query()
                .orderByDesc("liked")
                .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));

        List<Blog> records = page.getRecords();
        records.forEach(blog -> {
            fillAuthor(blog);
            fillLikedState(blog);
        });
        return Result.ok(records);
    }

    @Override
    public Result queryBlogById(Long id) {
        Blog blog = getById(id);
        if (blog == null) {
            return Result.fail("笔记不存在！");
        }
        fillAuthor(blog);
        fillLikedState(blog);
        return Result.ok(blog);
    }

    @Override
    public Result likeBlog(Long id) {
        Long userId = UserHolder.getUser().getId();
        String key = BLOG_LIKED_KEY + id;

        Double score = stringRedisTemplate.opsForZSet().score(key, userId.toString());
        if (score == null) {
            // 未点赞：数据库计数 +1，再把用户写进 ZSet
            boolean success = update().setSql("liked = liked + 1").eq("id", id).update();
            if (success) {
                stringRedisTemplate.opsForZSet().add(key, userId.toString(), System.currentTimeMillis());
            }
        } else {
            // 已点赞：数据库计数 -1，再从 ZSet 移除
            boolean success = update().setSql("liked = liked - 1").eq("id", id).update();
            if (success) {
                stringRedisTemplate.opsForZSet().remove(key, userId.toString());
            }
        }
        return Result.ok();
    }

    @Override
    public Result queryBlogLikes(Long id) {
        String key = BLOG_LIKED_KEY + id;
        // ZSet 按 score（点赞时间）升序取前 5 个，即最早点赞的 5 人
        Set<String> top5 = stringRedisTemplate.opsForZSet().range(key, 0, 4);
        if (top5 == null || top5.isEmpty()) {
            return Result.ok(Collections.emptyList());
        }

        List<Long> ids = top5.stream().map(Long::valueOf).collect(Collectors.toList());
        String idStr = StrUtil.join(",", ids);
        // ZSet 里没有用户昵称和头像，需要回表；ORDER BY FIELD 保持点赞顺序
        List<UserDTO> users = userService.query()
                .in("id", ids).last("ORDER BY FIELD(id," + idStr + ")").list()
                .stream()
                .map(user -> BeanUtil.copyProperties(user, UserDTO.class))
                .collect(Collectors.toList());

        return Result.ok(users);
    }

    @Override
    public Result saveBlog(Blog blog) {
        UserDTO user = UserHolder.getUser();
        blog.setUserId(user.getId());

        boolean success = save(blog);
        if (!success) {
            return Result.fail("新增笔记失败！");
        }

        // 推模式：把新笔记写进每个粉丝的收件箱，粉丝刷 Feed 时只读自己的 ZSet
        List<Follow> follows = followService.query().eq("follow_user_id", blog.getUserId()).list();
        for (Follow follow : follows) {
            String feedKey = FEED_KEY + follow.getUserId();
            stringRedisTemplate.opsForZSet()
                    .add(feedKey, blog.getId().toString(), System.currentTimeMillis());
        }
        return Result.ok(blog.getId());
    }

    @Override
    public Result queryBlogOfFollow(Long max, Integer offset) {
        Long userId = UserHolder.getUser().getId();
        String key = FEED_KEY + userId;

        // 从 max 分往下取，跳过 offset 条，一次取 FEED_PAGE_SIZE 条
        Set<ZSetOperations.TypedTuple<String>> tuples = stringRedisTemplate.opsForZSet()
                .reverseRangeByScoreWithScores(key, 0, max, offset, FEED_PAGE_SIZE);
        if (tuples == null || tuples.isEmpty()) {
            return Result.ok();
        }

        // 同一毫秒可能有多条笔记，offset 要记录「最后一条相同 score 出现了几次」，
        // 否则翻页时会把上页末尾的笔记重复带出来
        List<Long> ids = new ArrayList<>(tuples.size());
        long minTime = 0L;
        int nextOffset = 1;
        for (ZSetOperations.TypedTuple<String> tuple : tuples) {
            ids.add(Long.valueOf(tuple.getValue()));
            long time = tuple.getScore().longValue();
            if (time == minTime) {
                nextOffset++;
            } else {
                minTime = time;
                nextOffset = 1;
            }
        }

        String idStr = StrUtil.join(",", ids);
        List<Blog> blogs = query().in("id", ids).last("ORDER BY FIELD(id," + idStr + ")").list();
        for (Blog blog : blogs) {
            fillAuthor(blog);
            fillLikedState(blog);
        }

        ScrollResult result = new ScrollResult();
        result.setList(blogs);
        result.setOffset(nextOffset);
        result.setMinTime(minTime);
        return Result.ok(result);
    }

    /** 填充笔记作者信息。 */
    private void fillAuthor(Blog blog) {
        User user = userService.getById(blog.getUserId());
        if (user != null) {
            blog.setName(user.getNickName());
            blog.setIcon(user.getIcon());
        }
    }

    /** 标记当前登录用户是否点过赞；未登录时直接跳过。 */
    private void fillLikedState(Blog blog) {
        UserDTO user = UserHolder.getUser();
        if (user == null) {
            return;
        }
        String key = BLOG_LIKED_KEY + blog.getId();
        Double score = stringRedisTemplate.opsForZSet().score(key, user.getId().toString());
        blog.setIsLike(score != null);
    }
}
