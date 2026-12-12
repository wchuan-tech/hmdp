package com.xiangli.modules.ai.dto;

import com.xiangli.modules.shop.entity.Shop;

/**
 * 助手回复里可以点击跳转的实体。
 * <p>
 * 只由后端根据**库里查到的那几条记录**生成，不让模型自己编 id / URL——
 * 模型只负责说人话，链接的准确性由代码保证。
 *
 * @param type 实体类型，目前只有 shop
 * @param id   实体 id
 * @param name 展示名（店名）
 * @param url  前端路由地址，例如 #/shop/12
 */
public record ChatLink(String type, Long id, String name, String url) {
}
