package com.xiangli.modules.ai.shop;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.xiangli.modules.shop.entity.Shop;

/** 每次创建独立条件，避免不同工具调用之间共享可变的查询对象。 */
public final class ShopSearchQuery {
    public static final int LIMIT = 5;

    private ShopSearchQuery() {}

    public static QueryWrapper<Shop> eligible() {
        return new QueryWrapper<Shop>().notLike("name", "seedshop");
    }

    public static QueryWrapper<Shop> ranked(String area) {
        QueryWrapper<Shop> query = eligible();
        if (StrUtil.isNotBlank(area)) {
            query.like("area", area);
        }
        return query.orderByDesc("score").orderByDesc("comments").last("LIMIT " + LIMIT);
    }
}
