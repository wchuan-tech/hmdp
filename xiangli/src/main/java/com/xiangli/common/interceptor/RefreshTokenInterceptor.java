package com.xiangli.common.interceptor;

import com.xiangli.common.constant.RedisConstants;
import com.xiangli.common.context.UserHolder;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.user.dto.UserDTO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.HandlerInterceptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Slf4j
public class RefreshTokenInterceptor implements HandlerInterceptor {

    static final String AUTH_UNAVAILABLE = RefreshTokenInterceptor.class.getName() + ".unavailable";
    private final StringRedisTemplate stringRedisTemplate;
    private volatile long retryAt;

    public RefreshTokenInterceptor(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        UserHolder.removeUser();
        String token = request.getHeader("authorization");
        if (StrUtil.isBlank(token)) {
            return true;
        }
        // 短暂跳过故障中的会话库。公开接口按游客访问，受保护接口由 LoginInterceptor 拒绝。
        if (System.currentTimeMillis() < retryAt) {
            request.setAttribute(AUTH_UNAVAILABLE, true);
            return true;
        }
        String key = RedisConstants.LOGIN_USER_KEY + token;
        Map<Object, Object> data;
        try {
            data = stringRedisTemplate.opsForHash().entries(key);
        } catch (DataAccessException e) {
            retryAt = System.currentTimeMillis() + 2000;
            request.setAttribute(AUTH_UNAVAILABLE, true);
            log.warn("会话读取失败，暂停读取 2 秒，异常类型 {}", e.getClass().getSimpleName());
            return true;
        }
        if (data.isEmpty()) {
            return true;
        }
        UserDTO user = BeanUtil.fillBeanWithMap(data, new UserDTO(), false);
        if (user.getId() == null) {
            return true;
        }
        try {
            stringRedisTemplate.expire(key, RedisConstants.LOGIN_USER_TTL, TimeUnit.MINUTES);
        } catch (DataAccessException e) {
            // 已读到有效会话，续期失败不改变本次已验证的身份。
            log.warn("会话续期失败，异常类型 {}", e.getClass().getSimpleName());
        }
        UserHolder.saveUser(user);
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) throws Exception {
        UserHolder.removeUser();
    }
}
