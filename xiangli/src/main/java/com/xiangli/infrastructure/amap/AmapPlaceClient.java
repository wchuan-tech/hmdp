package com.xiangli.infrastructure.amap;

import cn.hutool.core.util.StrUtil;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;

/**
 * 高德「关键字搜索」API 客户端。
 * <p>
 * 对应接口：{@code GET https://restapi.amap.com/v3/place/text}，参数与
 * {@code tools/import-amap-shops.ps1} 里的旧脚本保持一致，保证导入结果可对比。
 * <p>
 * 这里只负责「发请求 + 把响应交给解析器」，重试、限流、降级由上层同步服务决定。
 */
@Component
public class AmapPlaceClient {

    private final AmapProperties properties;
    private final AmapPlaceParser parser;
    private final RestClient restClient;

    public AmapPlaceClient(AmapProperties properties, AmapPlaceParser parser) {
        this.properties = properties;
        this.parser = parser;

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(1000, properties.getConnectTimeoutMillis())))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMillis(Math.max(1000, properties.getReadTimeoutMillis())));

        this.restClient = RestClient.builder()
                .baseUrl(properties.getBaseUrl())
                .requestFactory(requestFactory)
                .build();
    }

    /**
     * 按关键词搜索某个城市的 POI。
     *
     * @param keyword 关键词，例如「美食」「KTV」
     * @param city    城市名或 adcode，例如「桂林」
     * @return POI 列表，无结果时返回空列表
     */
    public List<AmapPoi> search(String keyword, String city) {
        if (StrUtil.isBlank(properties.getKey())) {
            throw new AmapApiException("未配置高德 Web 服务 Key（xiangli.amap.key / XIANGLI_AMAP_KEY）", "MISSING_KEY");
        }
        String trimmedKeyword = StrUtil.blankToDefault(keyword, "").trim();
        String trimmedCity = StrUtil.blankToDefault(city, properties.getCity()).trim();
        int offset = Math.max(1, Math.min(properties.getPageSize(), 25));

        URI uri = UriComponentsBuilder.fromHttpUrl(properties.getBaseUrl())
                .path("/v3/place/text")
                .queryParam("key", properties.getKey())
                .queryParam("keywords", trimmedKeyword)
                .queryParam("city", trimmedCity)
                .queryParam("citylimit", "true")
                .queryParam("offset", offset)
                .queryParam("page", 1)
                .queryParam("extensions", "all")
                .encode()
                .build()
                .toUri();

        try {
            String body = restClient.get()
                    .uri(uri)
                    .retrieve()
                    .body(String.class);
            return parser.parse(body);
        } catch (AmapApiException e) {
            throw e;
        } catch (RestClientException e) {
            throw new AmapApiException("调用高德接口失败：" + e.getMessage(), "", e);
        }
    }
}
