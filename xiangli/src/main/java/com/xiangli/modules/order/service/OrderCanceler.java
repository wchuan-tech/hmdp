package com.xiangli.modules.order.service;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.xiangli.modules.order.entity.VoucherOrder;
import com.xiangli.modules.order.enums.SeckillKeyEnum;
import com.xiangli.modules.order.mapper.VoucherOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 取消订单并回补库存。
 * <p>
 * 单独抽出来是为了打破循环依赖：
 * 超时任务的处理器不能依赖 {@code IVoucherOrderService}（那边又依赖异步任务服务），
 * 所以这里只依赖 Mapper 和 SeckillVoucherService。
 * <p>
 * 两个写操作都必须幂等：用 {@code status = 1} 做条件更新，谁把状态改掉谁负责回补库存。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderCanceler {

    private final VoucherOrderMapper voucherOrderMapper;
    private final ISeckillVoucherService seckillVoucherService;
    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 取消订单并回补库存。
     *
     * @param orderId 订单号
     * @param reason  取消原因（仅用于日志）
     * @return true 表示本次真的取消了；false 表示订单不存在或已不是「未支付」状态
     */
    public boolean cancel(Long orderId, String reason) {
        VoucherOrder order = voucherOrderMapper.selectById(orderId);
        if (order == null) {
            log.warn("订单 {} 不存在，跳过取消", orderId);
            return false;
        }

        // 只有「未支付」能取消：条件更新天然幂等，重复执行不会重复回补
        int updated = voucherOrderMapper.update(null, new UpdateWrapper<VoucherOrder>()
                .set("status", VoucherOrder.STATUS_CANCELED)
                .eq("id", orderId)
                .eq("status", VoucherOrder.STATUS_UNPAID));
        if (updated == 0) {
            log.info("订单 {} 当前状态为 {}，无需取消", orderId, order.getStatus());
            return false;
        }

        // 回补库存：DB 与 Redis 各一份，同时把用户从已购集合里移除，允许重新抢
        seckillVoucherService.update()
                .setSql("stock = stock + 1")
                .eq("voucher_id", order.getVoucherId())
                .update();
        stringRedisTemplate.opsForValue().increment(SeckillKeyEnum.STOCK.key(order.getVoucherId()));
        stringRedisTemplate.opsForSet().remove(
                SeckillKeyEnum.ORDERED_USER.key(order.getVoucherId()), order.getUserId().toString());

        log.info("订单 {} 已取消（{}），券 {} 库存已回补", orderId, reason, order.getVoucherId());
        return true;
    }
}
