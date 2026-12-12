package com.xiangli.modules.order.service;

import com.xiangli.modules.order.entity.SeckillVoucher;

import com.xiangli.common.result.Result;
import com.xiangli.modules.order.entity.VoucherOrder;
import com.baomidou.mybatisplus.extension.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IVoucherOrderService extends IService<VoucherOrder> {

    Result seckillVoucher(Long voucherId);

    void createVoucherOrder(VoucherOrder voucherOrder);

    /** 我的订单（keyset 分页，按订单号倒序） */
    Result queryMyOrders(Integer status, Integer size, Long lastId);

    /** 订单详情，只能查自己的 */
    Result queryOrder(Long orderId);

    /** 模拟支付：未支付 → 已支付 */
    Result payOrder(Long orderId);

    /** 取消订单：未支付 → 已取消，并回补库存 */
    Result cancelOrder(Long orderId);

    /** 核销：已支付 → 已核销 */
    Result useOrder(Long orderId);

    /** 申请退款：已支付 → 退款中；真正的退款由延迟任务完成 */
    Result refundOrder(Long orderId);
}
