package com.xiangli.modules.order.controller;

import com.xiangli.modules.order.entity.SeckillVoucher;
import com.xiangli.modules.order.entity.Voucher;

import com.xiangli.common.result.Result;
import com.xiangli.modules.order.service.IVoucherOrderService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;

/**
 * 优惠券订单接口。
 * <p>
 * 秒杀入口只做 Redis 预扣减，落库异步；
 * 下单后会在本地消息表里排一条「超时未支付自动取消」的延迟任务。
 */
@RestController
@RequestMapping("/voucher-order")
public class VoucherOrderController {

    @Resource
    private IVoucherOrderService voucherOrderService;

    /** 秒杀下单 */
    @PostMapping("seckill/{id}")
    public Result seckillVoucher(@PathVariable("id") Long voucherId) {
        return voucherOrderService.seckillVoucher(voucherId);
    }

    /**
     * 我的订单（keyset 分页，按订单号倒序）
     *
     * @param status 可选状态过滤：1 待支付 2 已支付 3 已核销 4 已取消
     * @param size   每页条数，默认 10
     * @param lastId 上一页最后一条的订单号，首页不传
     */
    @GetMapping("/my")
    public Result myOrders(@RequestParam(value = "status", required = false) Integer status,
                           @RequestParam(value = "size", defaultValue = "10") Integer size,
                           @RequestParam(value = "lastId", required = false) Long lastId) {
        return voucherOrderService.queryMyOrders(status, size, lastId);
    }

    /** 订单详情（只能查自己的） */
    @GetMapping("/{id}")
    public Result orderDetail(@PathVariable("id") Long orderId) {
        return voucherOrderService.queryOrder(orderId);
    }

    /** 模拟支付 */
    @PostMapping("/{id}/pay")
    public Result pay(@PathVariable("id") Long orderId) {
        return voucherOrderService.payOrder(orderId);
    }

    /** 取消订单并回补库存 */
    @PostMapping("/{id}/cancel")
    public Result cancel(@PathVariable("id") Long orderId) {
        return voucherOrderService.cancelOrder(orderId);
    }

    /** 核销：已支付 → 已核销 */
    @PostMapping("/{id}/use")
    public Result use(@PathVariable("id") Long orderId) {
        return voucherOrderService.useOrder(orderId);
    }

    /** 申请退款：已支付 → 退款中，退款由延迟任务异步完成 */
    @PostMapping("/{id}/refund")
    public Result refund(@PathVariable("id") Long orderId) {
        return voucherOrderService.refundOrder(orderId);
    }
}
