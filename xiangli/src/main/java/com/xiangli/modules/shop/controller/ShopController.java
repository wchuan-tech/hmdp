package com.xiangli.modules.shop.controller;


import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xiangli.common.result.Result;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.service.IShopService;
import com.xiangli.common.constant.SystemConstants;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;
import java.util.List;

/**
 * <p>
 * 前端控制器
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@RestController
@RequestMapping("/shop")
public class ShopController {

    @Resource
    public IShopService shopService;

    /**
     * 根据id查询商铺信息
     * @param id 商铺id
     * @return 商铺详情数据
     */
    @GetMapping("/{id}")
    public Result queryShopById(@PathVariable("id") Long id) {
        return shopService.queryById(id);
    }

    /**
     * 新增商铺信息
     * @param shop 商铺数据
     * @return 商铺id
     */
    @PostMapping
    public Result saveShop(@RequestBody Shop shop) {
        // 写入数据库
        shopService.save(shop);
        // 返回店铺id
        return Result.ok(shop.getId());
    }

    /**
     * 更新商铺信息
     * @param shop 商铺数据
     * @return 无
     */
    @PutMapping
    public Result updateShop(@RequestBody Shop shop) {
        // 写入数据库

        return shopService.update(shop);
    }

    /**
     * 根据商铺类型分页查询商铺信息
     * <p>
     * 不带坐标时走 keyset 分页（lastId 递增）；带坐标时走 Redis GEO，仍按 current 取页。
     *
     * @param typeId 商铺类型
     * @param size   每页条数
     * @param lastId 上一页最后一条的 id，首页不传
     */
    @GetMapping("/of/type")
    public Result queryShopByType(
            @RequestParam("typeId") Integer typeId,
            @RequestParam(value = "current", defaultValue = "1") Integer current,
            @RequestParam(value = "x",required = false) Double x,
            @RequestParam(value = "y",required = false) Double y,
            @RequestParam(value = "size", defaultValue = "5") Integer size,
            @RequestParam(value = "lastId", required = false) Long lastId
    ) {
        return shopService.queryShopByType(typeId, current, x, y, size, lastId);
    }

    /**
     * 按库中坐标整体重建 Redis GEO 索引（批量导入店铺后调用一次）
     * @return 重建的店铺数量
     */
    @PostMapping("/geo/rebuild")
    public Result rebuildGeo() {
        return shopService.rebuildGeo();
    }

    /**
     * 根据商铺名称关键字分页查询商铺信息（keyset 分页）
     *
     * @param name   商铺名称关键字
     * @param size   每页条数
     * @param lastId 上一页最后一条的 id，首页不传
     */
    @GetMapping("/of/name")
    public Result queryShopByName(
            @RequestParam(value = "name", required = false) String name,
            @RequestParam(value = "size", defaultValue = "5") Integer size,
            @RequestParam(value = "lastId", required = false) Long lastId
    ) {
        // 注意：name 是前导通配，本身仍要全表扫；但去掉 OFFSET 和 COUNT 后，翻页成本不再随页码增长
        List<Shop> records = shopService.query()
                .like(StrUtil.isNotBlank(name), "name", name)
                .gt(lastId != null, "id", lastId)
                .orderByAsc("id")
                .last("LIMIT " + clampSize(size))
                .list();
        return Result.ok(records);
    }

    /** 单页上限，防止前端传 size=100000 把全表拉回来 */
    private static int clampSize(Integer size) {
        if (size == null || size <= 0) {
            return SystemConstants.DEFAULT_PAGE_SIZE;
        }
        return Math.min(size, SystemConstants.MAX_PAGE_SIZE);
    }
}
