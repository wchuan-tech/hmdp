package com.xiangli.modules.order.service;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.xiangli.common.result.Result;
import com.xiangli.modules.order.entity.PayRecord;
import com.xiangli.modules.order.entity.Voucher;
import com.xiangli.modules.order.entity.VoucherOrder;
import com.xiangli.modules.order.mapper.PayRecordMapper;
import com.xiangli.modules.order.mapper.VoucherMapper;
import com.xiangli.modules.order.mapper.VoucherOrderMapper;
import com.xiangli.modules.user.entity.User;
import com.xiangli.modules.user.mapper.UserMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * 余额支付。
 * <p>
 * 这里才是「钱」真正发生的地方，闪购下单只负责预占库存：
 * <ol>
 *   <li>校验订单归属与状态（只有待支付能付）；</li>
 *   <li><b>扣余额用条件更新</b> {@code balance >= amount}，并发下不会扣成负数；</li>
 *   <li>订单 1 → 2，条件更新保证只有一次成功；</li>
 *   <li>写支付流水，{@code (order_id, direction)} 唯一索引兜底防重复扣款。</li>
 * </ol>
 * 任一步失败都会回滚，不会出现「扣了钱、订单没变」。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentService {

    private final VoucherOrderMapper voucherOrderMapper;
    private final VoucherMapper voucherMapper;
    private final UserMapper userMapper;
    private final PayRecordMapper payRecordMapper;

    /**
     * 余额支付订单。
     *
     * @param orderId 订单号
     * @param userId  当前登录用户（调用方已从登录态取到）
     */
    @Transactional
    public Result pay(Long orderId, Long userId) {
        VoucherOrder order = voucherOrderMapper.selectById(orderId);
        if (order == null || !userId.equals(order.getUserId())) {
            return Result.fail("订单不存在");
        }
        if (order.getStatus() == null || order.getStatus() != VoucherOrder.STATUS_UNPAID) {
            return Result.fail("订单当前状态不可支付");
        }

        long amount = payableAmount(order.getVoucherId());
        if (amount > 0) {
            // 关键：条件更新，余额不足时影响 0 行，直接从数据库层挡住负数
            int deducted = userMapper.update(null, new UpdateWrapper<User>()
                    .setSql("balance = balance - " + amount)
                    .eq("id", userId)
                    .ge("balance", amount));
            if (deducted == 0) {
                return Result.fail("余额不足，还需 " + formatYuan(amount) + " 元");
            }
        }

        int updated = voucherOrderMapper.update(null, new UpdateWrapper<VoucherOrder>()
                .set("status", VoucherOrder.STATUS_PAID)
                .set("pay_time", LocalDateTime.now())
                .eq("id", orderId)
                .eq("status", VoucherOrder.STATUS_UNPAID));
        if (updated == 0) {
            // 并发下另一个请求已经付过，抛异常回滚上面的扣款
            throw new IllegalStateException("订单已被支付，请勿重复提交");
        }

        payRecordMapper.insert(new PayRecord()
                .setOrderId(orderId)
                .setUserId(userId)
                .setAmount(amount)
                .setDirection(PayRecord.DIRECTION_PAY)
                .setChannel(PayRecord.CHANNEL_BALANCE)
                .setStatus(1));

        log.info("订单 {} 余额支付成功：用户 {}，扣款 {} 分", orderId, userId, amount);
        return Result.ok(VoucherOrder.statusText(VoucherOrder.STATUS_PAID));
    }

    /**
     * 退款入账。幂等：靠 {@code (order_id, direction=2)} 唯一索引，重复调用只入账一次。
     */
    @Transactional
    public void refund(VoucherOrder order) {
        long amount = payableAmount(order.getVoucherId());
        if (amount <= 0) {
            return;
        }
        try {
            payRecordMapper.insert(new PayRecord()
                    .setOrderId(order.getId())
                    .setUserId(order.getUserId())
                    .setAmount(amount)
                    .setDirection(PayRecord.DIRECTION_REFUND)
                    .setChannel(PayRecord.CHANNEL_BALANCE)
                    .setStatus(1));
        } catch (DuplicateKeyException e) {
            log.info("订单 {} 已退过款，跳过", order.getId());
            return;
        }
        userMapper.update(null, new UpdateWrapper<User>()
                .setSql("balance = balance + " + amount)
                .eq("id", order.getUserId()));
        log.info("订单 {} 退款成功：用户 {}，入账 {} 分", order.getId(), order.getUserId(), amount);
    }

    /** 订单应付金额：取券的 pay_value（分），券不存在时按 0 处理 */
    private long payableAmount(Long voucherId) {
        Voucher voucher = voucherMapper.selectById(voucherId);
        if (voucher == null || voucher.getPayValue() == null) {
            return 0L;
        }
        return voucher.getPayValue();
    }

    private static String formatYuan(long fen) {
        return String.format("%.2f", fen / 100.0);
    }
}
