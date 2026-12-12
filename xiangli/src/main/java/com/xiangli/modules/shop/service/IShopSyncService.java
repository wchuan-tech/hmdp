package com.xiangli.modules.shop.service;

import com.xiangli.modules.shop.dto.ShopSyncRequest;
import com.xiangli.modules.shop.dto.ShopSyncResult;

/**
 * 店铺数据同步：调用高德 API 拉取真实 POI，并据此重建 tb_shop 中的城市数据。
 */
public interface IShopSyncService {

    /**
     * 执行一次同步。
     *
     * @throws IllegalStateException 未配置 Key、分类为空或一条数据都没抓到
     */
    ShopSyncResult sync(ShopSyncRequest request);
}
