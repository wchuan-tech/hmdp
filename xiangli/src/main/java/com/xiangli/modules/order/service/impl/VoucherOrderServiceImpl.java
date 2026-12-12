package com.xiangli.modules.order.service.impl;

import com.xiangli.modules.order.entity.SeckillVoucher;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.xiangli.modules.order.dto.OrderVO;
import com.xiangli.common.result.Result;
import com.xiangli.modules.order.entity.Voucher;
import com.xiangli.modules.order.entity.VoucherOrder;
import com.xiangli.modules.order.mapper.VoucherOrderMapper;
import com.xiangli.infrastructure.mq.VoucherOrderConsumer;
import com.xiangli.infrastructure.task.IAsyncTaskService;
import com.xiangli.modules.order.service.ISeckillVoucherService;
import com.xiangli.modules.order.service.IVoucherOrderService;
import com.xiangli.modules.order.service.IVoucherService;
import com.xiangli.modules.order.service.OrderCanceler;
import com.xiangli.modules.order.service.PaymentService;
import com.xiangli.infrastructure.task.CancelOrderHandler;
import com.xiangli.infrastructure.task.RefundOrderHandler;
import com.xiangli.common.id.RedisIdWorker;
import com.xiangli.common.context.UserHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * <p>
 * 秒杀下单服务实现
 * </p>
 * <p>
 * 一次秒杀分两段：
 * <ol>
 *   <li>请求线程：执行 {@code seckill.lua} 做 Redis 原子预扣减（判库存、判一人一单、扣库存、记用户、XADD），
 *       成功后立即返回订单号，不等数据库；</li>
 *   <li>后台线程：{@link VoucherOrderConsumer} 消费 {@code stream.orders}，加分布式锁后走事务落库。</li>
 * </ol>
 * 两段之间通过 Redis Stream 解耦，请求链路只依赖 Redis。
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {

    private static final DefaultRedisScript<Long> SECKILL_SCRIPT;

    static {
        SECKILL_SCRIPT = new DefaultRedisScript<>();
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }

    private final ISeckillVoucherService seckillVoucherService;
    private final RedisIdWorker redisIdWorker;
    private final StringRedisTemplate stringRedisTemplate;
    private final IAsyncTaskService asyncTaskService;
    private final OrderCanceler orderCanceler;
    private final IVoucherService voucherService;
    private final PaymentService paymentService;

    /** 订单未支付自动取消的时限（分钟） */
    @Value("${xiangli.order.timeout-minutes:30}")
    private long timeoutMinutes;

    /** 退款处理延迟（秒）：模拟支付渠道异步回调 */
    @Value("${xiangli.order.refund-delay-seconds:10}")
    private long refundDelaySeconds;

    /**
     * 秒杀入口：只做 Redis 预扣减，落库交给 {@link VoucherOrderConsumer} 异步完成。
     * <p>
     * 脚本返回 0 表示拿到资格，此时订单号已经随 XADD 进入 stream.orders，
     * 直接返回给前端即可，不需要也不应该在这里拿事务代理。
     */
    @Override
    public Result seckillVoucher(Long voucherId) {
        Long userId = UserHolder.getUser().getId();
        long orderId = redisIdWorker.nextId("order");

        Long result = stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Collections.emptyList(),
                voucherId.toString(), userId.toString(), String.valueOf(orderId));

        if (result == null) {
            log.error("秒杀脚本返回 null，voucherId={}, userId={}", voucherId, userId);
            return Result.fail("秒杀失败，请稍后重试");
        }

        int r = result.intValue();
        if (r != 0) {
            return Result.fail(r == 1 ? "库存不足" : "不能重复下单");
        }
        // 订单号 18 位，超过 JS 的安全整数范围，必须按字符串返回
        return Result.ok(String.valueOf(orderId));
    }

    /**
     * 真正的落库，由 {@link VoucherOrderConsumer} 调用。
     * <p>
     * 必须从别的 Bean 调用，走的是容器里的 AOP 代理，事务才会生效；
     * 同类内部调用（this.createVoucherOrder）不会触发事务。
     */
    @Override
    @Transactional
    public void createVoucherOrder(VoucherOrder voucherOrder) {
        Long userId = voucherOrder.getUserId();

        // 一人一单兜底：Lua 层已经拦过一次，这里防消息重投
        // MyBatis-Plus 3.5 起 count() 返回 Long
        Long count = query()
                .eq("user_id", userId)
                .eq("voucher_id", voucherOrder.getVoucherId())
                .count();
        if (count > 0) {
            log.warn("用户 {} 已购买券 {}，忽略重复消息", userId, voucherOrder.getVoucherId());
            return;
        }

        // 乐观扣减兜底：stock > 0 作为更新条件，天然防超卖
        boolean success = seckillVoucherService.update()
                .setSql("stock = stock - 1")
                .eq("voucher_id", voucherOrder.getVoucherId())
                .gt("stock", 0)
                .update();
        if (!success) {
            log.warn("券 {} 库存不足，下单失败，userId={}", voucherOrder.getVoucherId(), userId);
            return;
        }

        save(voucherOrder);

        // 超时未支付自动取消：入队一条延迟任务。
        // 和订单在同一个事务里（本地消息表的价值就在这里：订单提交它才提交，订单回滚它也回滚）。
        asyncTaskService.enqueue(
                CancelOrderHandler.TYPE,
                "cancel:order:" + voucherOrder.getId(),
                voucherOrder.getId().toString(),
                Duration.ofMinutes(timeoutMinutes));
    }

    @Override
    public Result queryMyOrders(Integer status, Integer size, Long lastId) {
        Long userId = UserHolder.getUser().getId();
        List<VoucherOrder> orders = query()
                .eq("user_id", userId)
                .eq(status != null, "status", status)
                .lt(lastId != null, "id", lastId)
                .orderByDesc("id")
                .last("LIMIT " + clampSize(size))
                .list();
        return Result.ok(toVOList(orders));
    }

    @Override
    public Result queryOrder(Long orderId) {
        VoucherOrder order = getById(orderId);
        if (order == null || !UserHolder.getUser().getId().equals(order.getUserId())) {
            return Result.fail("订单不存在");
        }
        return Result.ok(toVOList(List.of(order)).get(0));
    }

    @Override
    public Result payOrder(Long orderId) {
        // 真正扣钱在 PaymentService：校验归属、扣余额、改状态、记流水，同一个事务
        return paymentService.pay(orderId, UserHolder.getUser().getId());
    }

    @Override
    public Result cancelOrder(Long orderId) {
        VoucherOrder order = getById(orderId);
        if (order == null || !UserHolder.getUser().getId().equals(order.getUserId())) {
            return Result.fail("订单不存在");
        }
        if (!orderCanceler.cancel(orderId, "用户主动取消")) {
            return Result.fail("订单当前状态不可取消");
        }
        return Result.ok();
    }

    @Override
    public Result useOrder(Long orderId) {
        VoucherOrder order = getById(orderId);
        if (order == null || !UserHolder.getUser().getId().equals(order.getUserId())) {
            return Result.fail("订单不存在");
        }
        int updated = baseMapper.update(null, new UpdateWrapper<VoucherOrder>()
                .set("status", VoucherOrder.STATUS_USED)
                .set("use_time", LocalDateTime.now())
                .eq("id", orderId)
                .eq("status", VoucherOrder.STATUS_PAID));
        if (updated == 0) {
            return Result.fail("只有已支付订单可以核销");
        }
        return Result.ok(VoucherOrder.statusText(VoucherOrder.STATUS_USED));
    }

    @Override
    public Result refundOrder(Long orderId) {
        VoucherOrder order = getById(orderId);
        if (order == null || !UserHolder.getUser().getId().equals(order.getUserId())) {
            return Result.fail("订单不存在");
        }
        // 已核销的订单不能退款：条件更新里限定 status=2，核销过就直接 0 行
        int updated = baseMapper.update(null, new UpdateWrapper<VoucherOrder>()
                .set("status", VoucherOrder.STATUS_REFUNDING)
                .eq("id", orderId)
                .eq("status", VoucherOrder.STATUS_PAID));
        if (updated == 0) {
            return Result.fail("只有已支付且未核销的订单可以退款");
        }

        // 退款交给延迟任务处理：模拟支付渠道异步回调
        asyncTaskService.enqueue(
                RefundOrderHandler.TYPE,
                "refund:order:" + orderId,
                orderId.toString(),
                Duration.ofSeconds(refundDelaySeconds));
        return Result.ok(VoucherOrder.statusText(VoucherOrder.STATUS_REFUNDING));
    }

    /** 订单 + 券信息拼成展示对象；券按 id 批量查，避免 N+1 */
    private List<OrderVO> toVOList(List<VoucherOrder> orders) {
        if (orders == null || orders.isEmpty()) {
            return List.of();
        }
        Set<Long> voucherIds = orders.stream()
                .map(VoucherOrder::getVoucherId)
                .collect(Collectors.toSet());
        Map<Long, Voucher> voucherMap = voucherService.listByIds(voucherIds).stream()
                .collect(Collectors.toMap(Voucher::getId, Function.identity()));

        return orders.stream().map(order -> {
            Voucher voucher = voucherMap.get(order.getVoucherId());
            return new OrderVO(
                    String.valueOf(order.getId()),
                    order.getVoucherId(),
                    voucher == null ? null : voucher.getTitle(),
                    voucher == null ? null : voucher.getActualValue(),
                    voucher == null ? null : voucher.getPayValue(),
                    voucher == null ? null : voucher.getShopId(),
                    order.getStatus(),
                    VoucherOrder.statusText(order.getStatus()),
                    order.getCreateTime(),
                    order.getPayTime());
        }).collect(Collectors.toList());
    }

    private static int clampSize(Integer size) {
        if (size == null || size <= 0) {
            return 10;
        }
        return Math.min(size, 50);
    }
}
