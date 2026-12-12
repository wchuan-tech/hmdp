package com.xiangli.modules.social.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.xiangli.common.result.Result;
import com.xiangli.modules.user.dto.UserDTO;
import com.xiangli.modules.social.entity.Follow;
import com.xiangli.modules.user.entity.User;
import com.xiangli.modules.social.mapper.FollowMapper;
import com.xiangli.modules.social.service.IFollowService;
import com.xiangli.modules.user.service.IUserService;
import com.xiangli.common.context.UserHolder;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.xiangli.common.constant.RedisConstants.FOLLOW_KEY;

/**
 * 关注服务实现。
 * <p>
 * 关注关系双写：数据库 {@code tb_follow} 是权威数据，Redis 的 {@code follows:{userId}} 集合
 * 用于「共同关注」求交集。取关时先删库、成功后再从集合移除。
 */
@Service
public class FollowServiceImpl extends ServiceImpl<FollowMapper, Follow> implements IFollowService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private IUserService userService;

    @Override
    public Result follow(Long followUserId, Boolean isFollow) {
        Long userId = UserHolder.getUser().getId();
        if (userId.equals(followUserId)) {
            return Result.fail("不能关注自己");
        }
        String key = FOLLOW_KEY + userId;

        if (Boolean.TRUE.equals(isFollow)) {
            // tb_follow 现在有 (user_id, follow_user_id) 唯一约束，
            // 重复点击关注时不能直接 save，否则会抛 DuplicateKeyException。
            Long count = query()
                    .eq("user_id", userId)
                    .eq("follow_user_id", followUserId)
                    .count();
            if (count == 0) {
                Follow follow = new Follow();
                follow.setUserId(userId);
                follow.setFollowUserId(followUserId);
                try {
                    save(follow);
                } catch (DuplicateKeyException e) {
                    // 并发下两个请求同时通过 count 检查，唯一约束会拦住后一个；
                    // 此时说明已经关注成功，按幂等处理即可。
                }
            }
            // 已存在时也要补一次 Redis，避免数据库和关注集合不一致
            stringRedisTemplate.opsForSet().add(key, followUserId.toString());
        } else {
            boolean removed = remove(new QueryWrapper<Follow>()
                    .eq("user_id", userId)
                    .eq("follow_user_id", followUserId));
            if (removed) {
                stringRedisTemplate.opsForSet().remove(key, followUserId.toString());
            }
        }
        return Result.ok();
    }

    @Override
    public Result isFollow(Long followUserId) {
        Long userId = UserHolder.getUser().getId();
        // MyBatis-Plus 3.5 起 count() 返回 Long
        Long count = query()
                .eq("user_id", userId)
                .eq("follow_user_id", followUserId)
                .count();
        return Result.ok(count > 0);
    }

    @Override
    public Result queryFollows(Long userId, Integer size, String lastTime, Long lastId) {
        return queryPage(userId, "user_id", "follow_user_id", size, lastTime, lastId);
    }

    @Override
    public Result queryFans(Long userId, Integer size, String lastTime, Long lastId) {
        return queryPage(userId, "follow_user_id", "user_id", size, lastTime, lastId);
    }

    /**
     * 键集（keyset）分页。
     * <p>
     * 不用 OFFSET：翻到第 5000 页时 OFFSET 要扫掉 9.9 万条索引项（实测 295 ms），
     * 而 keyset 每次都是「索引等值 + 范围扫描 + 取 21 条」，耗时与页码无关。
     * <p>
     * 游标用 (create_time, id) 两段：同一秒可能有多条关注记录，只靠时间会翻丢或翻重。
     * 二级索引末尾自带主键，所以 (follow_user_id, create_time) 实际等价于三段索引。
     *
     * @param ownerField  关系落在谁身上（关注列表用 user_id，粉丝列表用 follow_user_id）
     * @param lastTime    上一页最后一条的 create_time，首页传 null
     * @param lastId      上一页最后一条的 id，首页传 null
     */
    private Result queryPage(Long userId, String ownerField, String targetField,
                             Integer size, String lastTime, Long lastId) {
        int limit = clampSize(size);

        QueryWrapper<Follow> wrapper = new QueryWrapper<Follow>()
                .eq(ownerField, userId)
                .orderByDesc("create_time")
                .orderByDesc("id")
                // 多取一条用来判断 hasMore，省掉一次 COUNT
                .last("LIMIT " + (limit + 1));

        if (StrUtil.isNotBlank(lastTime) && lastId != null) {
            wrapper.apply("(create_time < {0} OR (create_time = {0} AND id < {1}))", lastTime, lastId);
        }

        List<Follow> rows = list(wrapper);
        boolean hasMore = rows.size() > limit;
        List<Follow> page = hasMore ? rows.subList(0, limit) : rows;

        boolean fans = "follow_user_id".equals(ownerField);
        List<Long> ids = page.stream()
                .map(f -> fans ? f.getUserId() : f.getFollowUserId())
                .collect(Collectors.toList());

        String nextCursor = null;
        if (hasMore && !page.isEmpty()) {
            Follow last = page.get(page.size() - 1);
            nextCursor = last.getCreateTime().format(CURSOR_TIME_FORMAT) + "_" + last.getId();
        }

        Map<String, Object> data = new LinkedHashMap<>(4);
        data.put("records", toUserDTOs(ids));
        data.put("hasMore", hasMore);
        data.put("nextCursor", nextCursor);
        return Result.ok(data);
    }

    /** 默认每页条数，与前端保持一致 */
    private static final int DEFAULT_PAGE_SIZE = 20;
    /** 单页上限，防止前端传个 100000 又把全量拉回来 */
    private static final int MAX_PAGE_SIZE = 100;
    /** 游标里时间部分的格式，必须和 MySQL timestamp 的秒级精度一致 */
    private static final DateTimeFormatter CURSOR_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static int clampSize(Integer size) {
        if (size == null || size <= 0) {
            return DEFAULT_PAGE_SIZE;
        }
        return Math.min(size, MAX_PAGE_SIZE);
    }

    private List<UserDTO> toUserDTOs(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyList();
        }
        List<Long> distinctIds = new ArrayList<>(new LinkedHashSet<>(ids));
        Map<Long, User> userMap = userService.listByIds(distinctIds).stream()
                .collect(Collectors.toMap(User::getId, user -> user));
        List<UserDTO> result = new ArrayList<>(distinctIds.size());
        for (Long id : distinctIds) {
            User user = userMap.get(id);
            if (user != null) {
                result.add(BeanUtil.copyProperties(user, UserDTO.class));
            }
        }
        return result;
    }

    /** 共同关注最多返回多少条：交集可能几十万，全量 IN 查询会拖垮数据库 */
    private static final int COMMON_LIMIT = 200;

    @Override
    public Result followCommons(Long id) {
        Long userId = UserHolder.getUser().getId();
        // 两人的关注集合求交集，即为共同关注
        Set<String> intersect = stringRedisTemplate.opsForSet()
                .intersect(FOLLOW_KEY + userId, FOLLOW_KEY + id);
        if (intersect == null || intersect.isEmpty()) {
            return Result.ok(Collections.emptyList());
        }

        // 按 id 倒序取前 200 个：既限制了 IN 的大小，也保证每次返回顺序稳定
        List<Long> ids = intersect.stream()
                .map(Long::valueOf)
                .sorted(Comparator.reverseOrder())
                .limit(COMMON_LIMIT)
                .collect(Collectors.toList());

        Map<Long, User> userMap = userService.listByIds(ids).stream()
                .collect(Collectors.toMap(User::getId, user -> user));
        List<UserDTO> users = ids.stream()
                .map(userMap::get)
                .filter(Objects::nonNull)
                .map(user -> BeanUtil.copyProperties(user, UserDTO.class))
                .collect(Collectors.toList());
        return Result.ok(users);
    }
}
