package com.xiangli.modules.shop.service.impl;

import com.xiangli.modules.shop.entity.ShopType;
import com.xiangli.modules.shop.mapper.ShopTypeMapper;
import com.xiangli.modules.shop.service.IShopTypeService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import org.springframework.stereotype.Service;

/**
 * 店铺分类（tb_shop_type）服务实现，当前只提供 MyBatis-Plus 的通用 CRUD。
 */
@Service
public class ShopTypeServiceImpl extends ServiceImpl<ShopTypeMapper, ShopType> implements IShopTypeService {

}
