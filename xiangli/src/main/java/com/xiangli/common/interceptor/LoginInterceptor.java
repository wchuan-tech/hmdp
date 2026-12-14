package com.xiangli.common.interceptor;

import com.xiangli.common.context.UserHolder;

import org.springframework.web.servlet.HandlerInterceptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

public class LoginInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if (UserHolder.getUser() == null) {
            if (Boolean.TRUE.equals(request.getAttribute(RefreshTokenInterceptor.AUTH_UNAVAILABLE))) {
                response.setStatus(503);
                response.setHeader("Retry-After", "2");
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("""
                        {"success":false,"errorMsg":"登录服务暂时不可用，请稍后重试"}
                        """);
            } else {
                response.setStatus(401);
            }
            return false;
        }

        return true;
    }
}
