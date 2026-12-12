package com.xiangli.modules.shop.dto;

import com.xiangli.modules.shop.entity.Shop;

import java.util.List;

/**
 * 店铺同步结果，直接作为 {@code POST /shop/sync} 的 data 返回。
 *
 * @param city             本次同步的城市
 * @param dryRun           是否演练模式
 * @param fetched          抓取并映射成功的店铺数（去重后）
 * @param saved            实际写入的店铺数，演练模式为 0
 * @param deleted          删除的旧店铺数，未开启 clearOld 或演练模式为 0
 * @param skipped          因名称/坐标缺失或重复被跳过的 POI 数
 * @param imagesDownloaded 成功下载到本地的图片数
 * @param elapsedMs        总耗时
 * @param typeStats        各分类抓取明细
 * @param warnings         局部失败信息（单个分类失败、GEO 重建失败等）
 * @param preview          前 5 条店铺预览
 */
public record ShopSyncResult(
        String city,
        boolean dryRun,
        int fetched,
        int saved,
        int deleted,
        int skipped,
        int imagesDownloaded,
        long elapsedMs,
        List<TypeStat> typeStats,
        List<String> warnings,
        List<Shop> preview
) {

    /**
     * 单个分类的抓取统计。
     *
     * @param typeId   分类 id（tb_shop_type.id）
     * @param typeName 分类名称
     * @param keyword  实际使用的高德搜索关键词
     * @param fetched  该分类映射成功的店铺数
     */
    public record TypeStat(Long typeId, String typeName, String keyword, int fetched) {
    }
}
