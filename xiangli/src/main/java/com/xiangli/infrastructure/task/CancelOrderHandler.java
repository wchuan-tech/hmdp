package com.xiangli.infrastructure.task;

import com.xiangli.modules.order.service.OrderCanceler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 订单超时取消任务。
 * <p>
 * 下单落库时入队，延迟 {@code xiangli.order.timeout-minutes} 分钟执行；
 * 到期时如果订单还是「未支付」，就取消并回补库存。
 * <p>
 * 这是 Redis Stream 做不到的事——Stream 没有延迟消息，只能靠定时扫表，
 * 而扫表要么精度差（1 分钟一次），要么成本高（全表扫）。本地消息表刚好补上这块。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CancelOrderHandler implements AsyncTaskHandler {

    public static final String TYPE = "CANCEL_ORDER";

    private final OrderCanceler orderCanceler;

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void handle(String payload) {
        Long orderId = Long.valueOf(payload.trim());
        boolean canceled = orderCanceler.cancel(orderId, "超时未支付");
        if (!canceled) {
            // 已支付/已取消都算正常：任务本身成功，只是没有副作用
            log.info("订单 {} 无需超时取消（可能已支付或已取消）", orderId);
        }
    }
}
