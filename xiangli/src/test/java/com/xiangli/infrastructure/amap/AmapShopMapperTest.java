package com.xiangli.infrastructure.amap;

import com.xiangli.modules.shop.entity.Shop;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * POI -> Shop 字段规则的离线测试。
 */
class AmapShopMapperTest {

    private final AmapShopMapper mapper = new AmapShopMapper();

    @Test
    void mapsAllBusinessFields() {
        AmapPoi poi = new AmapPoi(
                "B0FF001", "椿记烧鹅（象山店）", "餐饮服务", "中山中路12号", "象山区",
                110.290123, 25.273456, 4.6, 88.4, "10:00-21:30",
                List.of("https://example.com/1.jpg", "https://example.com/2.jpg"));

        Shop shop = mapper.toShop(poi, 1L, "桂林");

        assertThat(shop.getName()).isEqualTo("椿记烧鹅（象山店）");
        assertThat(shop.getTypeId()).isEqualTo(1L);
        assertThat(shop.getArea()).isEqualTo("桂林·象山区");
        assertThat(shop.getAddress()).isEqualTo("中山中路12号");
        assertThat(shop.getX()).isEqualTo(110.290123);
        assertThat(shop.getY()).isEqualTo(25.273456);
        assertThat(shop.getScore()).isEqualTo(46);
        assertThat(shop.getAvgPrice()).isEqualTo(88L);
        assertThat(shop.getOpenHours()).isEqualTo("10:00-21:30");
        assertThat(shop.getImages()).isEqualTo("https://example.com/1.jpg,https://example.com/2.jpg");
        assertThat(shop.getSold()).isZero();
        assertThat(shop.getComments()).isZero();
    }

    @Test
    void appliesDefaultsForMissingRatingCostAndHours() {
        AmapPoi poi = new AmapPoi(
                "B0FF002", "无评分店", "", "", "七星区",
                110.3, 25.2, 0.0, null, "", List.of());

        Shop shop = mapper.toShop(poi, 1L, "桂林");

        assertThat(shop.getScore()).isEqualTo(AmapShopMapper.DEFAULT_SCORE);
        assertThat(shop.getAvgPrice()).isEqualTo(AmapShopMapper.DEFAULT_AVG_PRICE);
        assertThat(shop.getOpenHours()).isEqualTo(AmapShopMapper.DEFAULT_OPEN_HOURS);
        assertThat(shop.getImages()).isEmpty();
        assertThat(shop.getAddress()).isEqualTo("桂林·七星区");
    }

    @Test
    void skipsPoiWithoutValidLocation() {
        assertThat(mapper.toShop(new AmapPoi("1", "无坐标", "", "", "象山区",
                null, null, 4.5, 50.0, "", List.of()), 1L, "桂林")).isNull();
        assertThat(mapper.toShop(new AmapPoi("2", "零坐标", "", "", "象山区",
                0.0, 0.0, 4.5, 50.0, "", List.of()), 1L, "桂林")).isNull();
        assertThat(mapper.toShop(new AmapPoi("3", " ", "", "", "象山区",
                110.0, 25.0, 4.5, 50.0, "", List.of()), 1L, "桂林")).isNull();
    }

    @Test
    void limitsImagesAndTruncatesOpenHours() {
        AmapPoi poi = new AmapPoi(
                "B0FF003", "图片很多", "", "地址", "秀峰区",
                110.29, 25.27, 4.4, 60.0,
                "09:00-12:00,13:00-18:00,19:00-22:00",
                List.of("https://example.com/1.jpg", "https://example.com/2.jpg",
                        "https://example.com/3.jpg", "https://example.com/4.jpg"));

        Shop shop = mapper.toShop(poi, 8L, "桂林");

        assertThat(shop.getImages().split(",")).hasSize(3);
        assertThat(shop.getOpenHours()).hasSize(AmapShopMapper.MAX_OPEN_HOURS_LENGTH);
    }
}
