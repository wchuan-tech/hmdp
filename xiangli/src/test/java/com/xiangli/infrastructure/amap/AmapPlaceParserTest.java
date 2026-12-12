package com.xiangli.infrastructure.amap;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 高德响应解析的离线单元测试，不依赖网络和 Spring 容器。
 */
class AmapPlaceParserTest {

    private final AmapPlaceParser parser = new AmapPlaceParser(new ObjectMapper());

    @Test
    void parsesPoiAndToleratesEmptyArrays() {
        String json = """
                {
                  "status": "1",
                  "info": "OK",
                  "infocode": "10000",
                  "pois": [
                    {
                      "id": "B0FF001",
                      "name": "椿记烧鹅（象山店）",
                      "type": "餐饮服务;中餐厅",
                      "address": "中山中路12号",
                      "adname": "象山区",
                      "location": "110.290123,25.273456",
                      "biz_ext": {"rating": "4.6", "cost": "88.00"},
                      "business": {"opentime": "10:00-21:30"},
                      "photos": [{"url": "https://example.com/1.jpg"}, {"url": "https://example.com/2.jpg"}]
                    },
                    {
                      "id": "B0FF002",
                      "name": "无评分店",
                      "adname": "七星区",
                      "location": "110.318765,25.254321",
                      "biz_ext": [],
                      "business": [],
                      "photos": []
                    }
                  ]
                }
                """;

        List<AmapPoi> pois = parser.parse(json);

        assertThat(pois).hasSize(2);
        AmapPoi first = pois.get(0);
        assertThat(first.name()).isEqualTo("椿记烧鹅（象山店）");
        assertThat(first.adname()).isEqualTo("象山区");
        assertThat(first.lng()).isEqualTo(110.290123);
        assertThat(first.lat()).isEqualTo(25.273456);
        assertThat(first.rating()).isEqualTo(4.6);
        assertThat(first.cost()).isEqualTo(88.0);
        assertThat(first.openTime()).isEqualTo("10:00-21:30");
        assertThat(first.photos()).containsExactly("https://example.com/1.jpg", "https://example.com/2.jpg");

        AmapPoi second = pois.get(1);
        assertThat(second.rating()).isNull();
        assertThat(second.cost()).isNull();
        assertThat(second.openTime()).isEmpty();
        assertThat(second.photos()).isEmpty();
    }

    @Test
    void throwsWhenAmapReturnsErrorStatus() {
        String json = """
                {"status":"0","info":"INVALID_USER_KEY","infocode":"10001","pois":[]}
                """;

        assertThatThrownBy(() -> parser.parse(json))
                .isInstanceOf(AmapApiException.class)
                .hasMessageContaining("INVALID_USER_KEY")
                .hasMessageContaining("10001");
    }

    @Test
    void returnsEmptyListWhenNoPois() {
        assertThat(parser.parse("{\"status\":\"1\",\"info\":\"OK\",\"pois\":[]}")).isEmpty();
    }
}
