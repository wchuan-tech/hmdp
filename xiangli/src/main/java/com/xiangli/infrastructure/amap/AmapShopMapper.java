package com.xiangli.infrastructure.amap;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.shop.entity.Shop;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 高德 POI -> tb_shop 实体映射。
 * <p>
 * 字段规则与旧脚本 {@code tools/import-amap-shops.ps1} 保持一致，避免同一批数据出现两种口径：
 * <ul>
 *   <li>{@code area} 统一为「城市·行政区」，没有行政区时只写城市；</li>
 *   <li>{@code score} 存「评分 × 10」，缺失或非法时按 45 处理；</li>
 *   <li>{@code avg_price} 四舍五入，缺失时按 60 处理；</li>
 *   <li>{@code images} 最多取 3 张，逗号分隔；</li>
 *   <li>{@code open_hours} 截断到 32 个字符（数据库列宽），缺失时按 09:00-22:00 处理。</li>
 * </ul>
 * 坐标缺失的 POI 直接丢弃：tb_shop 的 x/y 是 NOT NULL，且 GEO 索引也依赖有效坐标。
 */
@Component
public class AmapShopMapper {

    static final int DEFAULT_SCORE = 45;
    static final int DEFAULT_AVG_PRICE = 60;
    static final String DEFAULT_OPEN_HOURS = "09:00-22:00";
    static final int MAX_IMAGES = 3;
    static final int MAX_OPEN_HOURS_LENGTH = 32;

    /**
     * @return 可入库的店铺；名称为空或坐标无效时返回 null
     */
    public Shop toShop(AmapPoi poi, long typeId, String city) {
        if (poi == null || StrUtil.isBlank(poi.name())) {
            return null;
        }
        if (poi.lng() == null || poi.lat() == null || poi.lng() <= 0 || poi.lat() <= 0) {
            return null;
        }

        String area = buildArea(city, poi.adname());
        String address = StrUtil.isBlank(poi.address()) ? area : poi.address().trim();

        Shop shop = new Shop();
        shop.setName(poi.name().trim());
        shop.setTypeId(typeId);
        shop.setImages(buildImages(poi.photos()));
        shop.setArea(area);
        shop.setAddress(address);
        shop.setX(poi.lng());
        shop.setY(poi.lat());
        shop.setAvgPrice(buildAvgPrice(poi.cost()));
        shop.setSold(0);
        shop.setComments(0);
        shop.setScore(buildScore(poi.rating()));
        shop.setOpenHours(buildOpenHours(poi.openTime()));
        return shop;
    }

    private static String buildArea(String city, String adname) {
        String trimmedCity = StrUtil.blankToDefault(city, "").trim();
        String trimmedAdname = StrUtil.blankToDefault(adname, "").trim();
        if (trimmedAdname.isEmpty() || trimmedAdname.equals(trimmedCity)) {
            return trimmedCity;
        }
        return trimmedCity + "·" + trimmedAdname;
    }

    private static String buildImages(List<String> photos) {
        if (photos == null || photos.isEmpty()) {
            return "";
        }
        return photos.stream()
                .filter(StrUtil::isNotBlank)
                .map(String::trim)
                .distinct()
                .limit(MAX_IMAGES)
                .collect(Collectors.joining(","));
    }

    private static int buildScore(Double rating) {
        if (rating == null || rating <= 0 || rating > 5) {
            return DEFAULT_SCORE;
        }
        return (int) Math.round(rating * 10);
    }

    private static long buildAvgPrice(Double cost) {
        if (cost == null || cost <= 0) {
            return DEFAULT_AVG_PRICE;
        }
        return Math.max(1, Math.round(cost));
    }

    private static String buildOpenHours(String openTime) {
        String value = StrUtil.isBlank(openTime) ? DEFAULT_OPEN_HOURS : openTime.trim();
        return value.length() > MAX_OPEN_HOURS_LENGTH ? value.substring(0, MAX_OPEN_HOURS_LENGTH) : value;
    }
}
