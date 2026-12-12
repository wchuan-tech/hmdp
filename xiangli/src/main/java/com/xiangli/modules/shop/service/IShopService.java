package com.xiangli.modules.shop.service;

import com.xiangli.common.result.Result;
import com.xiangli.modules.shop.entity.Shop;
import com.baomidou.mybatisplus.extension.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IShopService extends IService<Shop> {

    Result queryById(Long id);

    Result update(Shop shop);

    /**
     * 按类型查店铺。
     * <p>
     * 不带坐标时走 keyset 分页（{@code lastId} 递增，与页码无关）；
     * 带坐标时走 Redis GEO，仍按 {@code current} 取页。
     */
    Result queryShopByType(Integer typeId, Integer current, Double x, Double y, Integer size, Long lastId);

    /**
     * 按库里的店铺坐标整体重建 Redis GEO 索引。
     * <p>
     * 批量导入 / 造数之后必须调一次，否则「附近店铺」只认同步那一刻写进去的旧数据。
     */
    Result rebuildGeo();
}
