package com.xiangli.modules.order.service.impl;

import com.xiangli.modules.order.entity.SeckillVoucher;
import com.xiangli.modules.order.mapper.SeckillVoucherMapper;
import com.xiangli.modules.order.service.ISeckillVoucherService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import org.springframework.stereotype.Service;

/**
 * 秒杀优惠券（tb_seckill_voucher）服务实现。
 * <p>
 * 与 {@code tb_voucher} 一对一，只维护库存和生效时间；真正的库存扣减由
 * {@code VoucherOrderServiceImpl#createVoucherOrder} 在事务中完成。
 */
@Service
public class SeckillVoucherServiceImpl extends ServiceImpl<SeckillVoucherMapper, SeckillVoucher> implements ISeckillVoucherService {

}
