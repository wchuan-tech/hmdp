package com.xiangli.integration;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 集成测试基类：用 Testcontainers 起 MySQL 与 Redis。
 * <p>
 * 容器是静态的，整个 JVM 只启动一次（多个测试类共享），避免每个类都拉一遍容器。
 * 数据源与 Redis 连接通过 {@link DynamicPropertySource} 覆盖 application-test.yaml 里的本机地址，
 * 所以跑集成测试不需要本机装 MySQL/Redis，也不会污染开发库。
 * <p>
 * 这些测试都打了 {@code @Tag("integration")}，由 surefire 默认排除；
 * 单独跑：{@code mvn test -Pintegration}。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
public abstract class AbstractIntegrationTest {

    protected static final MySQLContainer<?> MYSQL =
            new MySQLContainer<>(DockerImageName.parse("mysql:8.4"))
                    .withDatabaseName("xiangli")
                    .withUsername("test")
                    .withPassword("test");

    protected static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7"))
                    .withExposedPorts(6379)
                    .withCommand("redis-server", "--appendonly", "no");

    static {
        MYSQL.start();
        REDIS.start();
        // 本机镜像站拉不到 ryuk，关掉后需要自己收尾：JVM 退出时停容器
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                REDIS.stop();
            } catch (Exception ignored) {
            }
            try {
                MYSQL.stop();
            } catch (Exception ignored) {
            }
        }));
    }

    @DynamicPropertySource
    static void overrideProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }
}
