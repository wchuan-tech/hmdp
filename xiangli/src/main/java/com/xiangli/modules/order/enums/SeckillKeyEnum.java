package com.xiangli.modules.order.enums;

import cn.hutool.core.util.StrUtil;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 秒杀域 Redis key / 队列名 / 消费组名 的统一收敛。
 * <p>
 * 用 {@code {}} 作占位符，通过 {@link #key(Object...)} 拼接，例如：
 * <pre>
 *   SeckillKeyEnum.STOCK.key(1010L)        // seckill:stock:1010
 *   SeckillKeyEnum.ORDER_LOCK.key(1001L)   // lock:order:1001
 *   SeckillKeyEnum.ORDER_STREAM.key()      // stream.orders
 * </pre>
 * <b>注意：seckill.lua 里硬编码了同样的前缀，改这里必须同步改脚本。</b>
 */
@Getter
@RequiredArgsConstructor
public enum SeckillKeyEnum {

    /** 秒杀库存：seckill:stock:{voucherId} */
    STOCK("seckill:stock:{}", "秒杀券库存"),

    /** 已下单用户集合：seckill:order:{voucherId} */
    ORDERED_USER("seckill:order:{}", "已下单用户集合，用于一人一单判重"),

    /** 用户下单锁：lock:order:{userId} */
    ORDER_LOCK("lock:order:{}", "用户下单分布式锁"),

    /** 订单消息队列 */
    ORDER_STREAM("stream.orders", "订单消息队列"),

    /** 订单消息消费组 */
    ORDER_STREAM_GROUP("g1", "订单消息消费组"),

    /** 订单死信队列：投递次数超过上限的消息转到这里，不再无限重试 */
    ORDER_STREAM_DLQ("stream.orders.dlq", "订单死信队列");

    /** key 模板，可含 0 个或多个 {} 占位符 */
    private final String template;

    /** 用途说明，便于排查问题时反查 */
    private final String desc;

    /**
     * 拼接最终的 key / 名称，不带参数时直接返回模板本身。
     */
    public String key(Object... args) {
        if (args == null || args.length == 0) {
            return template;
        }
        return StrUtil.format(template, args);
    }
}
