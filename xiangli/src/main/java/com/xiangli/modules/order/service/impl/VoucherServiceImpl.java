package com.xiangli.modules.order.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.xiangli.common.result.Result;
import com.xiangli.modules.order.entity.SeckillVoucher;
import com.xiangli.modules.order.entity.Voucher;
import com.xiangli.modules.order.mapper.VoucherMapper;
import com.xiangli.modules.order.service.ISeckillVoucherService;
import com.xiangli.modules.order.service.IVoucherService;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.annotation.Resource;
import java.util.List;

import static com.xiangli.modules.order.enums.SeckillKeyEnum.STOCK;

/**
 * 优惠券服务实现。
 * <p>
 * 普通优惠券只做展示；秒杀券需要额外维护库存，新增时必须同步把库存预热到 Redis，
 * 因为秒杀脚本判定库存读的是 {@code seckill:stock:{voucherId}} 而不是数据库。
 */
@Service
public class VoucherServiceImpl extends ServiceImpl<VoucherMapper, Voucher> implements IVoucherService {

    @Resource
    private ISeckillVoucherService seckillVoucherService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public Result queryVoucherOfShop(Long shopId) {
        List<Voucher> vouchers = getBaseMapper().queryVoucherOfShop(shopId);
        return Result.ok(vouchers);
    }

    @Override
    @Transactional
    public void addSeckillVoucher(Voucher voucher) {
        save(voucher);
        // 秒杀信息与优惠券一对一，主键就是 voucherId
        SeckillVoucher seckillVoucher = new SeckillVoucher();
        seckillVoucher.setVoucherId(voucher.getId());
        seckillVoucher.setStock(voucher.getStock());
        seckillVoucher.setBeginTime(voucher.getBeginTime());
        seckillVoucher.setEndTime(voucher.getEndTime());
        seckillVoucherService.save(seckillVoucher);

        // 预热库存，lua 脚本直接 DECR 这个 key
        stringRedisTemplate.opsForValue()
                .set(STOCK.key(voucher.getId()), voucher.getStock().toString());
    }
}
