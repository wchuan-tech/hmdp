package com.xiangli.config;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Redisson 客户端配置。
 * <p>
 * Redisson 不走 Spring Data Redis 的自动配置，所以这里主动复用
 * {@code spring.data.redis.*}，避免同一份连接信息在两个地方维护：
 * 换 Redis 实例（虚拟机 / 本机 / Docker）只需要改 application.yaml。
 * <p>
 * Windows 版 Redis 默认没有密码，此时 {@code spring.data.redis.password} 留空即可。
 */
@Configuration
public class RedisConfig {

    @Value("${spring.data.redis.host:127.0.0.1}")
    private String host;

    @Value("${spring.data.redis.port:6379}")
    private int port;

    @Value("${spring.data.redis.password:}")
    private String password;

    @Value("${spring.data.redis.database:0}")
    private int database;

    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient() {
        Config config = new Config();
        SingleServerConfig single = config.useSingleServer()
                .setAddress("redis://" + host + ":" + port)
                .setDatabase(database)
                .setConnectTimeout(1000)
                .setTimeout(2000)
                .setRetryAttempts(1);
        if (password != null && !password.isBlank()) {
            single.setPassword(password);
        }
        return Redisson.create(config);
    }
}
