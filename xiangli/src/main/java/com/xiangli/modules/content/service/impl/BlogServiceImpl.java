package com.xiangli.modules.content.service.impl;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.xiangli.common.result.Result;
import com.xiangli.common.result.ScrollResult;
import com.xiangli.modules.user.dto.UserDTO;
import com.xiangli.modules.content.entity.Blog;
import com.xiangli.modules.social.entity.Follow;
import com.xiangli.modules.content.mapper.BlogMapper;
import com.xiangli.modules.content.service.IBlogService;
import com.xiangli.modules.social.service.IFollowService;
import com.xiangli.modules.user.service.UserProfileQuery;
import com.xiangli.common.constant.SystemConstants;
import com.xiangli.common.context.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

import static com.xiangli.common.constant.RedisConstants.BLOG_LIKED_KEY;
import static com.xiangli.common.constant.RedisConstants.FEED_KEY;

/**
 * 探店笔记服务实现。
 * <p>
 * 三个和 Redis 结构相关的设计：
 * <ul>
 *   <li>点赞：{@code blog:liked:{blogId}} 用 ZSet，成员是用户 id，score 是点赞时间，
 *       既做去重又能按时间取「最早点赞的前 N 人」；</li>
 *   <li>关注推送：发笔记时把 id 推进每个粉丝的收件箱 {@code feed:{userId}}（推模式），
 *       粉丝刷 Feed 只读自己的收件箱，不用每次聚合；</li>
 *   <li>滚动分页：收件箱按 score 倒序取，翻页时把上一页最后一条的 score 当作下次的 max。</li>
 * </ul>
 */
@Slf4j
@Service
public class BlogServiceImpl extends ServiceImpl<BlogMapper, Blog> implements IBlogService {

    /** 滚动分页时，一次最多返回的笔记条数 */
    private static final int FEED_PAGE_SIZE = 2;

    // 推模式：一次读多少粉丝、单人收件箱最多保留多少条
    private static final int FEED_PUSH_BATCH = 500;
    private static final int FEED_MAX_SIZE = 1000;

    @Resource
    private UserProfileQuery userProfiles;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private IFollowService followService;

    @Resource(name = "feedPushExecutor")
    private Executor feedPushExecutor;

    @Override
    public Result queryHotBlog(Integer size, Long lastLiked, Long lastId) {
        // keyset 分页：用 (liked, id) 两段游标，翻到第几页都最多返回 limit 条
        int limit = clampSize(size);
        QueryWrapper<Blog> wrapper = new QueryWrapper<>();
        wrapper.orderByDesc("liked").orderByDesc("id").last("LIMIT " + limit);
        if (lastLiked != null && lastId != null) {
            wrapper.apply("(liked < {0} OR (liked = {0} AND id < {1}))", lastLiked, lastId);
        }

        List<Blog> records = list(wrapper);
        enrich(records);
        return Result.ok(records);
    }

    private static int clampSize(Integer size) {
        if (size == null || size <= 0) {
            return SystemConstants.MAX_PAGE_SIZE;
        }
        return Math.min(size, SystemConstants.MAX_PAGE_SIZE);
    }

    @Override
    public Result queryBlogById(Long id) {
        Blog blog = getById(id);
        if (blog == null) {
            return Result.fail("笔记不存在！");
        }
        enrich(List.of(blog));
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

        List<Long> ids = top5.stream().map(Long::valueOf).toList();
        return Result.ok(userProfiles.inOrder(ids));
    }

    @Override
    public Result saveBlog(Blog blog) {
        UserDTO user = UserHolder.getUser();
        blog.setUserId(user.getId());

        boolean success = save(blog);
        if (!success) {
            return Result.fail("新增笔记失败！");
        }

        // 推模式：把新笔记写进每个粉丝的收件箱。
        // 粉丝可能有几十万，同步做就是几十万次 ZADD，必须异步 + 分批：
        // 请求线程只负责落库和投递任务，推送在后台线程池里完成。
        final Long blogId = blog.getId();
        final Long authorId = blog.getUserId();
        try {
            feedPushExecutor.execute(() -> pushToFollowers(blogId, authorId));
        } catch (Exception e) {
            log.error("投递粉丝推送任务失败，blogId={}", blogId, e);
        }
        return Result.ok(blogId);
    }

    /**
     * 分批把笔记推给全体粉丝。
     * <p>
     * 两点控制：每批 500 行（内存可控），每批一次 pipeline（500 次 ZADD 合成一次往返）。
     * 顺便把每个收件箱裁剪到最近 {@link #FEED_MAX_SIZE} 条，避免 ZSet 无限增长。
     */
    private void pushToFollowers(Long blogId, Long authorId) {
        long start = System.currentTimeMillis();
        long lastFollowId = 0L;
        long score = System.currentTimeMillis();
        byte[] member = blogId.toString().getBytes(StandardCharsets.UTF_8);
        int pushed = 0;

        while (true) {
            List<Follow> batch = followService.query()
                    .eq("follow_user_id", authorId)
                    .gt("id", lastFollowId)
                    .orderByAsc("id")
                    .last("LIMIT " + FEED_PUSH_BATCH)
                    .list();
            if (batch.isEmpty()) {
                break;
            }

            stringRedisTemplate.executePipelined((RedisCallback<Object>) connection -> {
                for (Follow follow : batch) {
                    byte[] key = (FEED_KEY + follow.getUserId()).getBytes(StandardCharsets.UTF_8);
                    connection.zAdd(key, score, member);
                    // 只保留最近 FEED_MAX_SIZE 条，0 是最旧的
                    connection.zRemRange(key, 0, -FEED_MAX_SIZE - 1);
                }
                return null;
            });

            pushed += batch.size();
            lastFollowId = batch.get(batch.size() - 1).getId();
            if (batch.size() < FEED_PUSH_BATCH) {
                break;
            }
        }
        log.info("笔记 {} 推送完成：粉丝 {} 个，耗时 {} ms", blogId, pushed, System.currentTimeMillis() - start);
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
        enrich(blogs);

        ScrollResult result = new ScrollResult();
        result.setList(blogs);
        result.setOffset(nextOffset);
        result.setMinTime(minTime);
        return Result.ok(result);
    }

    private void enrich(List<Blog> blogs) {
        Map<Long, UserDTO> authors = userProfiles.byId(blogs.stream().map(Blog::getUserId).toList());
        UserDTO viewer = UserHolder.getUser();
        for (Blog blog : blogs) {
            UserDTO author = authors.get(blog.getUserId());
            if (author != null) {
                blog.setName(author.getNickName());
                blog.setIcon(author.getIcon());
            }
        }
        if (viewer == null || blogs.isEmpty()) {
            return;
        }

        String member = viewer.getId().toString();
        byte[] memberBytes = member.getBytes(StandardCharsets.UTF_8);
        List<Object> scores;
        try {
            scores = stringRedisTemplate.executePipelined((RedisCallback<Object>) connection -> {
                for (Blog blog : blogs) {
                    byte[] key = (BLOG_LIKED_KEY + blog.getId()).getBytes(StandardCharsets.UTF_8);
                    connection.zScore(key, memberBytes);
                }
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("批量查询笔记点赞状态失败，回退到逐条查询", e);
            applyLikeStatesIndividually(blogs, member);
            return;
        }

        if (scores == null || scores.size() != blogs.size()
                || scores.stream().anyMatch(Throwable.class::isInstance)) {
            log.warn("批量查询笔记点赞状态结果异常，回退到逐条查询");
            applyLikeStatesIndividually(blogs, member);
            return;
        }
        for (int i = 0; i < blogs.size(); i++) {
            blogs.get(i).setIsLike(scores.get(i) != null);
        }
    }

    private void applyLikeStatesIndividually(List<Blog> blogs, String member) {
        for (Blog blog : blogs) {
            String key = BLOG_LIKED_KEY + blog.getId();
            Double score = stringRedisTemplate.opsForZSet().score(key, member);
            blog.setIsLike(score != null);
        }
    }
}
