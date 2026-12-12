package com.xiangli.modules.shop.controller;

import com.xiangli.modules.shop.entity.Shop;

import cn.hutool.core.util.StrUtil;
import com.xiangli.infrastructure.amap.AmapProperties;
import com.xiangli.modules.shop.dto.ShopSyncRequest;
import com.xiangli.common.result.Result;
import com.xiangli.modules.shop.service.IShopSyncService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;
import jakarta.validation.Valid;

/**
 * 店铺数据同步接口。
 * <p>
 * 调用高德 API 拉取指定城市的真实店铺，并按「整体重建」策略刷新 tb_shop。
 * 请求示例：
 * <pre>
 * POST /shop/sync
 * Content-Type: application/json
 *
 * {"city":"桂林","perType":6,"clearOld":true,"downloadImages":true,"dryRun":true}
 * </pre>
 * 配置 {@code xiangli.amap.sync-token} 后需额外带 {@code X-Sync-Token} 请求头。
 * <p>
 * 该路径在 {@code /shop/**} 下，沿用现有免登录策略；上线到公网前务必设置 sync-token。
 */
@Slf4j
@RestController
@RequestMapping("/shop/sync")
public class ShopSyncController {

    @Resource
    private IShopSyncService shopSyncService;

    @Resource
    private AmapProperties amapProperties;

    @PostMapping
    public Result sync(@Valid @RequestBody(required = false) ShopSyncRequest request,
                       @RequestHeader(value = "X-Sync-Token", required = false) String token) {
        if (StrUtil.isNotBlank(amapProperties.getSyncToken())
                && !amapProperties.getSyncToken().equals(token)) {
            return Result.fail("同步口令错误");
        }
        try {
            return Result.ok(shopSyncService.sync(request));
        } catch (RuntimeException e) {
            log.error("店铺同步失败", e);
            return Result.fail(StrUtil.blankToDefault(e.getMessage(), "店铺同步失败"));
        }
    }
}
