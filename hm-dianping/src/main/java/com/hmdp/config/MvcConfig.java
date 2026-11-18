package com.hmdp.config;

import com.hmdp.utils.LoginInterceptor;
import com.hmdp.utils.RefreshTokenInterceptor;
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
                        "/user/code",
                        "/user/login",
                        "/blog/hot",
                        "/shop/**",
                        "/shop-type/**",
                        "/upload/**",
                        "/voucher/**"
                ).order(1);

        registry.addInterceptor(new RefreshTokenInterceptor(stringRedisTemplate))
                .addPathPatterns("/**")
                .order(0);
    }
}
