package com.xiangli.modules.order.dto;

import java.time.LocalDateTime;

/**
 * 订单列表/详情的展示对象（订单 + 券信息）。
 * <p>
 * {@code id} 用 String 而不是 Long：订单号是 Redis 生成的 18 位长整型，
 * 超过 JS 的 {@code Number.MAX_SAFE_INTEGER}（2^53-1），
 * 直接序列化成数字会在前端丢精度，导致「订单不存在」。
 *
 * @param id          订单号（字符串，前端原样回传）
 * @param voucherId   券 id
 * @param voucherTitle 券标题
 * @param actualValue 抵扣金额（分）
 * @param payValue    实付金额（分）
 * @param shopId      店铺 id
 * @param status      状态码
 * @param statusText  状态文案
 * @param createTime  下单时间
 * @param payTime     支付时间
 */
public record OrderVO(String id,
                      Long voucherId,
                      String voucherTitle,
                      Long actualValue,
                      Long payValue,
                      Long shopId,
                      Integer status,
                      String statusText,
                      LocalDateTime createTime,
                      LocalDateTime payTime) {
}
