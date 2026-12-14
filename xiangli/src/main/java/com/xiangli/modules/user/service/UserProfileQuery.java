package com.xiangli.modules.user.service;

import cn.hutool.core.bean.BeanUtil;
import com.xiangli.modules.user.dto.UserDTO;
import com.xiangli.modules.user.entity.User;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** 批量读取公开资料，供笔记、评论和关注列表使用。 */
@Service
public class UserProfileQuery {

    private final IUserService userService;

    public UserProfileQuery(IUserService userService) {
        this.userService = userService;
    }

    public Map<Long, UserDTO> byId(Collection<Long> ids) {
        return load(distinctIds(ids));
    }

    /** 按首次出现的顺序返回，跳过已删除的用户。 */
    public List<UserDTO> inOrder(List<Long> ids) {
        Set<Long> ordered = distinctIds(ids);
        Map<Long, UserDTO> profiles = load(ordered);
        return ordered.stream().map(profiles::get).filter(Objects::nonNull).toList();
    }

    private Set<Long> distinctIds(Collection<Long> ids) {
        Set<Long> distinct = new LinkedHashSet<>(ids);
        distinct.remove(null);
        return distinct;
    }

    private Map<Long, UserDTO> load(Set<Long> ids) {
        if (ids.isEmpty()) {
            return Collections.emptyMap();
        }
        return userService.listByIds(ids).stream()
                .collect(Collectors.toMap(User::getId, user -> BeanUtil.copyProperties(user, UserDTO.class)));
    }
}
