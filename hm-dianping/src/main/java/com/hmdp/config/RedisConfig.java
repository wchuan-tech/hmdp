package com.hmdp.config;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Redisson 客户端配置。
 * <p>
 * Redisson 独立于 Spring Data Redis 维护自己的连接配置，这里的地址和密码
 * 需要与 application.yaml 中的 {@code spring.redis.*} 保持一致。
 */
@Configuration
public class RedisConfig {

    private static final String REDIS_ADDRESS = "redis://192.168.88.128:6379";
    private static final String REDIS_PASSWORD = "123321";

    @Bean
    public RedissonClient redissonClient() {
        Config config = new Config();
        config.useSingleServer()
                .setAddress(REDIS_ADDRESS)
                .setPassword(REDIS_PASSWORD);
        return Redisson.create(config);
    }
}
