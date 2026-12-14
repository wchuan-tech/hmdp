package com.xiangli.modules.shop.service.impl;

import com.xiangli.modules.shop.mapper.ShopMapper;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.xiangli.infrastructure.amap.AmapPlaceClient;
import com.xiangli.infrastructure.amap.AmapPoi;
import com.xiangli.infrastructure.amap.AmapProperties;
import com.xiangli.infrastructure.amap.AmapShopMapper;
import com.xiangli.infrastructure.amap.ShopImageDownloader;
import com.xiangli.modules.shop.dto.ShopSyncRequest;
import com.xiangli.modules.shop.dto.ShopSyncResult;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.entity.ShopType;
import com.xiangli.modules.shop.service.IShopService;
import com.xiangli.modules.shop.service.IShopSyncService;
import com.xiangli.modules.shop.service.IShopTypeService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.xiangli.common.constant.RedisConstants.CACHE_SHOP_KEY;
import static com.xiangli.common.constant.RedisConstants.SHOP_GEO_KEY;

/**
 * 店铺数据同步实现。
 * <p>
 * 流程分三段，网络请求与数据库事务严格分开，避免边下载图片边占着事务连接：
 * <ol>
 *   <li>抓取：按 tb_shop_type 逐类调用高德关键字搜索，映射成 Shop 并按名称去重；</li>
 *   <li>图片：把高德图床图片下载到 nginx 目录，失败的保留原 URL；</li>
 *   <li>落库：一个短事务里删除该城市旧数据 + 批量插入，提交后再重建 Redis GEO 与清缓存。</li>
 * </ol>
 * 只要抓取阶段一条数据都没拿到，就不会碰数据库，避免「先删后失败」。
 */
@Slf4j
@Service
public class ShopSyncServiceImpl implements IShopSyncService {

    private static final int PREVIEW_SIZE = 5;
    private static final int MAX_PER_TYPE = 25;
    private static final int BATCH_SIZE = 100;

    private final AmapProperties properties;
    private final AmapPlaceClient placeClient;
    private final AmapShopMapper shopMapper;
    private final ShopImageDownloader imageDownloader;
    private final IShopService shopService;
    private final IShopTypeService shopTypeService;
    private final StringRedisTemplate stringRedisTemplate;
    private final TransactionTemplate transactionTemplate;

    public ShopSyncServiceImpl(AmapProperties properties,
                               AmapPlaceClient placeClient,
                               AmapShopMapper shopMapper,
                               ShopImageDownloader imageDownloader,
                               IShopService shopService,
                               IShopTypeService shopTypeService,
                               StringRedisTemplate stringRedisTemplate,
                               PlatformTransactionManager transactionManager) {
        this.properties = properties;
        this.placeClient = placeClient;
        this.shopMapper = shopMapper;
        this.imageDownloader = imageDownloader;
        this.shopService = shopService;
        this.shopTypeService = shopTypeService;
        this.stringRedisTemplate = stringRedisTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @Override
    public ShopSyncResult sync(ShopSyncRequest request) {
        long start = System.currentTimeMillis();
        ShopSyncRequest safeRequest = request == null
                ? new ShopSyncRequest(null, null, null, null, null)
                : request;

        String city = StrUtil.blankToDefault(StrUtil.trim(safeRequest.city()), properties.getCity()).trim();
        int perType = clamp(safeRequest.perType() == null ? properties.getPerType() : safeRequest.perType(),
                1, MAX_PER_TYPE);
        boolean clearOld = safeRequest.clearOld() == null || safeRequest.clearOld();
        boolean downloadImages = safeRequest.downloadImages() == null
                ? properties.isImageDownload()
                : safeRequest.downloadImages();
        boolean dryRun = Boolean.TRUE.equals(safeRequest.dryRun());

        if (StrUtil.isBlank(properties.getKey())) {
            throw new IllegalStateException("未配置高德 Web 服务 Key：请设置 xiangli.amap.key 或环境变量 XIANGLI_AMAP_KEY");
        }
        if (StrUtil.isBlank(city)) {
            throw new IllegalStateException("城市不能为空");
        }

        List<ShopType> types = shopTypeService.list(new LambdaQueryWrapper<ShopType>()
                .orderByAsc(ShopType::getSort)
                .orderByAsc(ShopType::getId));
        if (types.isEmpty()) {
            throw new IllegalStateException("tb_shop_type 为空，无法确定要抓取的店铺分类");
        }

        Map<String, Shop> uniqueShops = new LinkedHashMap<>();
        List<ShopSyncResult.TypeStat> typeStats = new ArrayList<>(types.size());
        List<String> warnings = new ArrayList<>();
        int skipped = 0;

        for (int i = 0; i < types.size(); i++) {
            ShopType type = types.get(i);
            String keyword = resolveKeyword(type);
            int fetched = 0;
            try {
                List<AmapPoi> pois = placeClient.search(keyword, city);
                for (AmapPoi poi : pois) {
                    if (fetched >= perType) {
                        break;
                    }
                    Shop shop = shopMapper.toShop(poi, type.getId(), city);
                    if (shop == null) {
                        skipped++;
                        continue;
                    }
                    if (uniqueShops.putIfAbsent(shop.getName(), shop) != null) {
                        skipped++;
                        continue;
                    }
                    fetched++;
                }
                log.info("分类「{}」使用关键词「{}」抓取到 {} 家店铺", type.getName(), keyword, fetched);
            } catch (RuntimeException e) {
                String warning = "分类「" + type.getName() + "」抓取失败：" + e.getMessage();
                warnings.add(warning);
                log.warn(warning);
            }
            typeStats.add(new ShopSyncResult.TypeStat(type.getId(), type.getName(), keyword, fetched));
            if (i < types.size() - 1) {
                sleep(properties.getRequestIntervalMillis());
            }
        }

        if (uniqueShops.isEmpty()) {
            throw new IllegalStateException("未从高德获取到任何店铺（城市=" + city + "），请检查 Key、配额与网络。"
                    + (warnings.isEmpty() ? "" : " " + String.join("；", warnings)));
        }

        List<Shop> shops = new ArrayList<>(uniqueShops.values());
        int imagesDownloaded = 0;
        if (!dryRun && downloadImages) {
            imagesDownloaded = imageDownloader.download(shops);
        }

        int deleted = 0;
        if (!dryRun) {
            List<Shop> batch = List.copyOf(shops);
            Integer deletedCount = transactionTemplate.execute(status -> {
                int removed = 0;
                if (clearOld) {
                    LambdaQueryWrapper<Shop> cityWrapper = new LambdaQueryWrapper<Shop>()
                            .likeRight(Shop::getArea, city);
                    long existing = shopService.count(cityWrapper);
                    if (existing > 0) {
                        shopService.remove(cityWrapper);
                        removed = (int) existing;
                    }
                }
                if (!shopService.saveBatch(batch, BATCH_SIZE)) {
                    throw new IllegalStateException("写入 tb_shop 失败");
                }
                return removed;
            });
            deleted = deletedCount == null ? 0 : deletedCount;
            log.info("店铺数据重建完成：删除 {} 条，写入 {} 条（城市={}）", deleted, shops.size(), city);

            rebuildGeoIndex(warnings);
            clearShopCache(warnings);
        }

        return new ShopSyncResult(
                city,
                dryRun,
                shops.size(),
                dryRun ? 0 : shops.size(),
                deleted,
                skipped,
                imagesDownloaded,
                System.currentTimeMillis() - start,
                List.copyOf(typeStats),
                List.copyOf(warnings),
                shops.stream().limit(PREVIEW_SIZE).toList()
        );
    }

    private String resolveKeyword(ShopType type) {
        String configured = properties.getTypeKeywords().get(type.getId());
        return StrUtil.isNotBlank(configured) ? configured.trim() : type.getName();
    }

    /**
     * 数据重建后 shop id 会整体变化，旧 GEO 索引必须清掉；
     * 同时把当前库里所有有效坐标的店铺重新写入对应的 shop:geo:{typeId}。
     * <p>
     * 直接复用 {@link com.xiangli.modules.shop.service.IShopService#rebuildGeo()}：
     * 那边是「分批扫描 + 分批 GEOADD」，不会把全表读进内存，也不会一店一往返。
     */
    private void rebuildGeoIndex(List<String> warnings) {
        try {
            Object indexed = shopService.rebuildGeo().getData();
            log.info("店铺 GEO 索引重建完成：{} 条", indexed);
        } catch (RuntimeException e) {
            log.warn("重建店铺 GEO 索引失败", e);
            warnings.add("重建 Redis GEO 索引失败：" + e.getMessage());
        }
    }

    /**
     * 店铺 id 变了，旧缓存不能继续命中，直接清空 cache:shop:*（演示数据量很小，keys 足够）。
     */
    private void clearShopCache(List<String> warnings) {
        try {
            long removed = clearCacheEntries(stringRedisTemplate);
            log.info("已清理店铺缓存 {} 个", removed);
        } catch (RuntimeException e) {
            log.warn("清理店铺缓存失败", e);
            warnings.add("清理 Redis 店铺缓存失败：" + e.getMessage());
        }
    }

    static long clearCacheEntries(StringRedisTemplate redis) {
        long removed = 0;
        var options = ScanOptions.scanOptions().match(CACHE_SHOP_KEY + "*").count(256).build();
        List<String> batch = new ArrayList<>(256);
        try (var keys = redis.scan(options)) {
            while (keys.hasNext()) {
                batch.add(keys.next());
                if (batch.size() == 256) {
                    removed += redis.unlink(batch);
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) {
                removed += redis.unlink(batch);
            }
        }
        return removed;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static void sleep(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
