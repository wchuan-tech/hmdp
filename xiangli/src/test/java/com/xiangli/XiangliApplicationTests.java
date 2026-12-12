package com.xiangli;

import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.user.entity.User;
import com.xiangli.modules.user.service.IUserService;
import com.xiangli.modules.shop.service.impl.ShopServiceImpl;
import com.xiangli.common.cache.CacheClient;
import com.xiangli.common.id.RedisIdWorker;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;

import jakarta.annotation.Resource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import cn.hutool.core.lang.UUID;

import static com.xiangli.common.constant.RedisConstants.*;

/**
 * 一次性数据准备与压测脚本。
 * <p>
 * 这些方法不是单元测试，而是初始化 Redis 数据的手动工具，需要连着可用的 MySQL/Redis 运行。
 * 生产环境对应的做法是启动时预热或定时任务，而不是靠人工点测试用例。
 */
@Disabled("手工数据准备工具：会写真实库与 Redis，不作为自动化测试执行")
@SpringBootTest
class XiangliApplicationTests {

    @Resource
    private IUserService userService;

    @Resource
    private CacheClient cacheClient;

    @Resource
    private ShopServiceImpl shopService;

    @Resource
    private RedisIdWorker redisIdWorker;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    /** 并发压测用的线程池 */
    private final ExecutorService es = Executors.newFixedThreadPool(500);


    /**
     * 造 N 个测试用户，并直接写入登录态，产出 JMeter 用的 tokens.csv。
     * <p>
     * 跳过“发短信 + 校验验证码”，直接构造 login:token:{token} 的 Hash，
     * 字段与 UserServiceImpl#login 写入的完全一致：id / nickName / icon。
     */
    @Test
    void prepareSeckillUsers() throws IOException {
        int userCount = 500;
        List<String> tokens = new ArrayList<>(userCount);

        for (int i = 0; i < userCount; i++) {
            String phone = String.format("139%08d", i);        // 13900000000 ~ 13900000499

            User user = userService.query().eq("phone", phone).one();
            if (user == null) {
                user = new User();
                user.setPhone(phone);
                user.setNickName("jmeter_" + i);
                userService.save(user);
            }

            String token = UUID.randomUUID().toString(true);
            Map<String, String> userMap = new HashMap<>(4);
            userMap.put("id", String.valueOf(user.getId()));
            userMap.put("nickName", user.getNickName());
            userMap.put("icon", "");

            String key = LOGIN_USER_KEY + token;
            stringRedisTemplate.opsForHash().putAll(key, userMap);
            stringRedisTemplate.expire(key, 2, TimeUnit.HOURS);   // 别设太短，压测期间会过期

            tokens.add(token);
        }

        // 给 JMeter 的 CSV Data Set Config 用，一行一个 token，不要表头
        Path csv = Paths.get("target", "tokens.csv");
        Files.createDirectories(csv.getParent());
        Files.write(csv, tokens, StandardCharsets.UTF_8);

        System.out.println("已生成 " + tokens.size() + " 个 token -> " + csv.toAbsolutePath());
    }

    /**
     * 验证 RedisIdWorker 在 300 线程 × 100 次并发下的唯一性与耗时。
     */
    @Test
    void testIdWorker() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(300);

        Runnable task = () -> {
            for (int i = 0; i < 100; i++) {
                redisIdWorker.nextId("order");
            }
            latch.countDown();
        };

        long begin = System.currentTimeMillis();
        for (int i = 0; i < 300; i++) {
            es.submit(task);
        }
        latch.await();
        long end = System.currentTimeMillis();
        System.out.println("time = " + (end - begin));
    }

    /**
     * 预热单个店铺的逻辑过期缓存，10 秒后即可观察到“返回旧值 + 异步重建”。
     */
    @Test
    void testSaveShop() {
        Shop shop = shopService.getById(1L);
        cacheClient.setWithLogicalExpire(CACHE_SHOP_KEY + 1L, shop, 10L, TimeUnit.SECONDS);
    }

    /**
     * 把全部店铺按类型写入 Redis GEO，供“按距离排序”的店铺列表使用。
     */
    @Test
    void loadShopData() {
        List<Shop> shops = shopService.list();
        Map<Long, List<Shop>> shopGroupByType = shops.stream()
                .collect(Collectors.groupingBy(Shop::getTypeId));

        for (Map.Entry<Long, List<Shop>> entry : shopGroupByType.entrySet()) {
            String key = SHOP_GEO_KEY + entry.getKey();
            List<RedisGeoCommands.GeoLocation<String>> locations = new ArrayList<>(entry.getValue().size());
            for (Shop shop : entry.getValue()) {
                locations.add(new RedisGeoCommands.GeoLocation<>(
                        shop.getId().toString(),
                        new Point(shop.getX(), shop.getY())));
            }
            stringRedisTemplate.opsForGeo().add(key, locations);
        }
    }

    /**
     * 验证 HyperLogLog 在百万级 UV 统计下的误差（100 万条数据占 12KB 左右）。
     */
    @Test
    void testHyperLogLog() {
        String[] values = new String[1000];
        for (int i = 0; i < 1000000; i++) {
            int j = i % 1000;
            values[j] = "user_" + i;
            if (j == 999) {
                stringRedisTemplate.opsForHyperLogLog().add("hl2", values);
            }
        }
        Long count = stringRedisTemplate.opsForHyperLogLog().size("hl2");
        System.out.println("count = " + count);
    }

}
