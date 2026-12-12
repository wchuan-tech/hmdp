package com.xiangli.infrastructure.amap;

import java.util.List;

/**
 * 从高德 POI 搜索结果里抽出来的、导入店铺真正需要的字段。
 * <p>
 * 高德原始响应里很多字段是「字符串或数组」二选一，且缺省值可能是空数组，
 * 所以先由 {@link AmapPlaceParser} 清洗成这个结构，后续映射逻辑就不必再关心 JSON 形状。
 *
 * @param id       高德 POI id
 * @param name     店铺名称
 * @param type     高德分类串
 * @param address  地址
 * @param adname   行政区，例如「临桂区」
 * @param lng      经度（GCJ-02）
 * @param lat      纬度（GCJ-02）
 * @param rating   评分，0~5，缺省为 null
 * @param cost     人均消费，缺省为 null
 * @param openTime 营业时间，例如「09:00-22:00」
 * @param photos   图片地址，按高德返回顺序
 */
public record AmapPoi(
        String id,
        String name,
        String type,
        String address,
        String adname,
        Double lng,
        Double lat,
        Double rating,
        Double cost,
        String openTime,
        List<String> photos
) {
}
