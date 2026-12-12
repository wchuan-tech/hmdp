package com.xiangli.modules.order.service;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.xiangli.modules.order.entity.VoucherOrder;
import com.xiangli.modules.order.enums.SeckillKeyEnum;
import com.xiangli.modules.order.mapper.VoucherOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 退款完成：退款中 → 已退款，并把券退回库存。
 * <p>
 * 和 {@link OrderCanceler} 一样，只用条件更新保证幂等：
 * 谁把状态从「退款中」改成「已退款」，谁负责回补库存，重复执行不会多退。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderRefunder {

    private final VoucherOrderMapper voucherOrderMapper;
    private final ISeckillVoucherService seckillVoucherService;
    private final StringRedisTemplate stringRedisTemplate;
    private final PaymentService paymentService;

    /**
     * 完成退款。
     *
     * @param orderId 订单号
     * @return true 表示本次真的退款成功；false 表示订单不存在或不是「退款中」
     */
    public boolean refund(Long orderId) {
        VoucherOrder order = voucherOrderMapper.selectById(orderId);
        if (order == null) {
            log.warn("订单 {} 不存在，跳过退款", orderId);
            return false;
        }

        int updated = voucherOrderMapper.update(null, new UpdateWrapper<VoucherOrder>()
                .set("status", VoucherOrder.STATUS_REFUNDED)
                .set("refund_time", LocalDateTime.now())
                .eq("id", orderId)
                .eq("status", VoucherOrder.STATUS_REFUNDING));
        if (updated == 0) {
            log.info("订单 {} 当前状态为 {}，无需退款", orderId, order.getStatus());
            return false;
        }

        // 券退回库存，允许别人重新抢
        seckillVoucherService.update()
                .setSql("stock = stock + 1")
                .eq("voucher_id", order.getVoucherId())
                .update();
        stringRedisTemplate.opsForValue().increment(SeckillKeyEnum.STOCK.key(order.getVoucherId()));
        stringRedisTemplate.opsForSet().remove(
                SeckillKeyEnum.ORDERED_USER.key(order.getVoucherId()), order.getUserId().toString());

        // 钱退回余额（幂等：pay_record 唯一索引保证只入账一次）
        paymentService.refund(order);

        log.info("订单 {} 已退款，券 {} 库存已回补", orderId, order.getVoucherId());
        return true;
    }
}
