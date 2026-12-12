package com.xiangli.modules.shop.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/**
 * 店铺同步请求。字段留空时使用 {@code xiangli.amap.*} 的默认配置。
 *
 * @param city          城市名，默认取配置里的「桂林」
 * @param perType       每个分类抓取数量，1~25
 * @param clearOld      是否先删除该城市旧店铺，默认 true
 * @param downloadImages 是否下载图片到本地，默认取配置
 * @param dryRun        只抓取和预览，不写数据库、不下载图片
 */
public record ShopSyncRequest(
        @Size(max = 32, message = "城市名不能超过 32 个字") String city,
        @Min(value = 1, message = "每个分类至少抓 1 条")
        @Max(value = 25, message = "每个分类最多抓 25 条") Integer perType,
        Boolean clearOld,
        Boolean downloadImages,
        Boolean dryRun
) {
}
