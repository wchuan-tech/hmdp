package com.xiangli.infrastructure.task;

import com.xiangli.modules.order.service.OrderRefunder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 退款处理任务。
 * <p>
 * 用户申请退款时只把订单置为「退款中」，真正的退款由这条延迟任务完成——
 * 模拟真实场景里「支付渠道异步处理、回调后我方入账」的过程。
 * 延迟时间由 {@code xiangli.order.refund-delay-seconds} 控制。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RefundOrderHandler implements AsyncTaskHandler {

    public static final String TYPE = "REFUND_ORDER";

    private final OrderRefunder orderRefunder;

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void handle(String payload) {
        Long orderId = Long.valueOf(payload.trim());
        boolean refunded = orderRefunder.refund(orderId);
        if (!refunded) {
            // 状态已不是「退款中」，说明被人工处理过或已退款，任务仍算成功
            log.info("订单 {} 无需退款处理", orderId);
        }
    }
}
