package com.xiangli.config;

import com.xiangli.modules.content.entity.Blog;
import com.xiangli.modules.order.entity.Voucher;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.user.entity.User;

import com.xiangli.common.interceptor.LoginInterceptor;
import com.xiangli.common.interceptor.RefreshTokenInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import jakarta.annotation.Resource;

/**
 * Web 层拦截器配置。
 * <p>
 * 两个拦截器分工：
 * <ol>
 *   <li>{@link RefreshTokenInterceptor}（order=0，最先执行）解析 token、把用户写进 ThreadLocal，
 *       并刷新有效期；请求结束在 afterCompletion 里清理 ThreadLocal。</li>
 *   <li>{@link LoginInterceptor}（order=1）只做登录校验，未登录返回 401；
 *       它被排除的路径是允许匿名访问的接口。</li>
 * </ol>
 * order 数字越小优先级越高，afterCompletion 则按相反顺序执行，所以清理动作放在最外层。
 */
@Configuration
public class MvcConfig implements WebMvcConfigurer {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new LoginInterceptor())
                .addPathPatterns("/**")
                .excludePathPatterns(
                        // 运维端点：生产应通过 management.server.port 单独暴露或加网络 ACL，
                        // 这里放行是为了本地能直接看健康检查与指标
                        "/actuator/**",
                        // 错误转发：未匹配路径会 forward 到 /error；不放行的话，
                        // 一个本该 404 的请求会被登录拦截器改写成 401
                        "/error",
                        "/user/code",
                        "/user/login",
                        "/blog/hot",
                        "/blog-comments/of/blog/**",
                        "/shop-comments/of/shop/**",
                        "/shop/**",
                        "/shop-type/**",
                        "/upload/**",
                        "/voucher/**",
                        // AI 是增强能力：摘要允许匿名看，草稿生成也不做登录拦截，
                        // 避免没登录时页面直接 401 而不是给出兜底文案
                        "/ai/**"
                ).order(1);

        registry.addInterceptor(new RefreshTokenInterceptor(stringRedisTemplate))
                .addPathPatterns("/**")
                .order(0);
    }
}
