package com.xiangli.modules.shop.service.impl;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.xiangli.common.result.Result;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.mapper.ShopMapper;
import com.xiangli.modules.shop.service.IShopService;
import com.xiangli.common.cache.CacheClient;
import com.xiangli.common.constant.SystemConstants;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.xiangli.common.constant.RedisConstants.CACHE_SHOP_KEY;
import static com.xiangli.common.constant.RedisConstants.SHOP_GEO_KEY;

/**
 * 店铺服务实现。
 * <p>
 * 缓存读写交给 {@link CacheClient} 统一处理，本类只负责业务编排：
 * <ul>
 *   <li>查询：Cache Aside，未命中回源数据库并写缓存，空值也缓存以穿透防护；</li>
 *   <li>更新：先改库、再删缓存，并在事务提交前后保持“删缓存”的先后关系；</li>
 *   <li>按类型翻页：带坐标时用 Redis GEO 取距离最近的一批店铺，再按距离回表排序。</li>
 * </ul>
 */
@Service
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements IShopService {

    /**
     * 店铺缓存时长。
     * <p>
     * 原来取 20 秒（为了演示过期重建），会让回源频率高到缓存几乎没意义；
     * 上量后统一按半小时，配合 {@code lock:shop:{id}} 互斥重建解决击穿。
     */
    private static final long SHOP_CACHE_TTL_SECONDS = 1800L;

    /** GEO 批量写入的分批大小，一次塞几万个成员会把单次往返拖到秒级 */
    private static final int GEO_BATCH_SIZE = 1000;

    /** 重建 GEO 时每次从库里扫多少行，避免全表读进内存 */
    private static final int GEO_SCAN_BATCH = 5000;

    /** 列表页单页上限：默认 5 条，最多 20 条，防止前端传 size 把全表拉回来 */
    private static int clampListSize(Integer size) {
        if (size == null || size <= 0) {
            return SystemConstants.DEFAULT_PAGE_SIZE;
        }
        return Math.min(size, 20);
    }

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private CacheClient cacheClient;

    @Override
    public Result queryById(Long id) {
        Shop shop = cacheClient.queryWithPassThrough(
                CACHE_SHOP_KEY, id, Shop.class, this::getById,
                SHOP_CACHE_TTL_SECONDS, TimeUnit.SECONDS);
        if (shop == null) {
            return Result.fail("店铺不存在");
        }
        return Result.ok(shop);
    }

    @Override
    @Transactional
    public Result update(Shop shop) {
        Long id = shop.getId();
        if (id == null) {
            return Result.fail("店铺id不能为空");
        }
        // 先更新数据库，再删除缓存，避免出现“旧值被回填”的时序问题
        updateById(shop);
        stringRedisTemplate.delete(CACHE_SHOP_KEY + id);
        return Result.ok();
    }

    @Override
    public Result queryShopByType(Integer typeId, Integer current, Double x, Double y, Integer size, Long lastId) {
        int limit = clampListSize(size);

        // 不带坐标：keyset 分页，按 id 递增取下一页，翻多深都只扫 limit 条
        if (x == null || y == null) {
            List<Shop> records = query()
                    .eq("type_id", typeId)
                    .gt(lastId != null, "id", lastId)
                    .orderByAsc("id")
                    .last("LIMIT " + limit)
                    .list();
            return Result.ok(records);
        }

        int from = (current - 1) * limit;
        int end = current * limit;

        // 一页的数据量大时，先只取 id 和距离，再回表拿完整信息
        String key = SHOP_GEO_KEY + typeId;
        GeoResults<RedisGeoCommands.GeoLocation<String>> results = stringRedisTemplate.opsForGeo()
                .search(key, GeoReference.fromCoordinate(x, y),
                        new Distance(5000),
                        RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs().includeDistance().limit(end));
        if (results == null) {
            return Result.ok(Collections.emptyList());
        }

        List<GeoResult<RedisGeoCommands.GeoLocation<String>>> content = results.getContent();
        if (content.size() <= from) {
            // 已翻过最后一页
            return Result.ok(Collections.emptyList());
        }

        List<Long> ids = new ArrayList<>(content.size());
        Map<String, Distance> distanceMap = new HashMap<>(content.size());
        content.stream().skip(from).forEach(result -> {
            String shopId = result.getContent().getName();
            ids.add(Long.valueOf(shopId));
            distanceMap.put(shopId, result.getDistance());
        });

        // 回表后仍要按 GEO 给出的距离顺序返回，所以用 ORDER BY FIELD 维持顺序
        String idStr = StrUtil.join(",", ids);
        List<Shop> shops = query().in("id", ids).last("ORDER BY FIELD(id," + idStr + ")").list();
        for (Shop shop : shops) {
            shop.setDistance(distanceMap.get(shop.getId().toString()).getValue());
        }
        return Result.ok(shops);
    }

    @Override
    public Result rebuildGeo() {
        // 分批扫描：每批 5000 行，内存只保留一批；不再把全表 5 万/百万行一次读进来
        Set<Long> clearedTypes = new HashSet<>();
        long lastId = 0L;
        int indexed = 0;

        while (true) {
            List<Shop> batch = query().select("id", "type_id", "x", "y")
                    .gt("id", lastId)
                    .orderByAsc("id")
                    .last("LIMIT " + GEO_SCAN_BATCH)
                    .list();
            if (batch.isEmpty()) {
                break;
            }

            Map<Long, List<RedisGeoCommands.GeoLocation<String>>> grouped = new HashMap<>();
            for (Shop shop : batch) {
                if (shop.getX() == null || shop.getY() == null || shop.getX() <= 0 || shop.getY() <= 0) {
                    continue;
                }
                grouped.computeIfAbsent(shop.getTypeId(), k -> new ArrayList<>())
                        .add(new RedisGeoCommands.GeoLocation<>(
                                shop.getId().toString(), new Point(shop.getX(), shop.getY())));
            }

            for (Map.Entry<Long, List<RedisGeoCommands.GeoLocation<String>>> entry : grouped.entrySet()) {
                String key = SHOP_GEO_KEY + entry.getKey();
                // 每种类型只在第一次遇到时清空，避免后续批次把前面写好的成员又删掉
                if (clearedTypes.add(entry.getKey())) {
                    stringRedisTemplate.delete(key);
                }
                List<RedisGeoCommands.GeoLocation<String>> locations = entry.getValue();
                for (int i = 0; i < locations.size(); i += GEO_BATCH_SIZE) {
                    stringRedisTemplate.opsForGeo().add(key,
                            locations.subList(i, Math.min(i + GEO_BATCH_SIZE, locations.size())));
                }
                indexed += locations.size();
            }

            lastId = batch.get(batch.size() - 1).getId();
            if (batch.size() < GEO_SCAN_BATCH) {
                break;
            }
        }
        return Result.ok(indexed);
    }
}
