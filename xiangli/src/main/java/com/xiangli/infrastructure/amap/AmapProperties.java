package com.xiangli.infrastructure.amap;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 高德 Web 服务 API 配置，对应 application.yaml 里的 {@code xiangli.amap.*}。
 * <p>
 * Key 不建议直接写进仓库：配置里写 {@code ${XIANGLI_AMAP_KEY:}}，运行时用环境变量注入即可。
 */
@Data
@Component
@ConfigurationProperties(prefix = "xiangli.amap")
public class AmapProperties {

    /** 高德 Web 服务 Key；只从配置/环境变量注入，不要写死在这里 */
    private String key = "";

    /** 高德 REST 接口地址 */
    private String baseUrl = "https://restapi.amap.com";

    /** 默认抓取城市 */
    private String city = "桂林";

    /** 每个分类抓取多少家店铺 */
    private int perType = 6;

    /** 单次请求返回条数，高德上限 25 */
    private int pageSize = 25;

    /** 相邻两个分类请求之间的间隔，避免触发个人 Key 的 QPS 限制 */
    private int requestIntervalMillis = 300;

    /** 建立连接超时 */
    private int connectTimeoutMillis = 5000;

    /** 读取响应超时 */
    private int readTimeoutMillis = 15000;

    /** 是否把高德图片下载到本地 nginx 目录 */
    private boolean imageDownload = true;

    /** 触发同步接口的口令；为空表示不校验（仅建议本机开发使用） */
    private String syncToken = "";

    /**
     * 店铺分类 id -> 高德搜索关键词。
     * <p>
     * 分类 id 与 tb_shop_type 对应；没配置的分类会退化为直接用分类名搜索。
     */
    private Map<Long, String> typeKeywords = defaultTypeKeywords();

    public static Map<Long, String> defaultTypeKeywords() {
        Map<Long, String> keywords = new LinkedHashMap<>();
        keywords.put(1L, "美食");
        keywords.put(2L, "KTV");
        keywords.put(3L, "美发");
        keywords.put(4L, "健身");
        keywords.put(5L, "足疗按摩");
        keywords.put(6L, "美容SPA");
        keywords.put(7L, "亲子游乐");
        keywords.put(8L, "酒吧");
        keywords.put(9L, "轰趴馆");
        keywords.put(10L, "美甲");
        return keywords;
    }
}
