package com.xiangli.modules.order;

import com.xiangli.common.context.UserHolder;
import com.xiangli.common.result.Result;
import com.xiangli.infrastructure.mq.VoucherOrderConsumer;
import com.xiangli.infrastructure.task.AsyncTask;
import com.xiangli.infrastructure.task.IAsyncTaskService;
import com.xiangli.infrastructure.task.RefundOrderHandler;
import com.xiangli.infrastructure.task.mapper.AsyncTaskMapper;
import com.xiangli.modules.order.entity.PayRecord;
import com.xiangli.modules.order.entity.SeckillVoucher;
import com.xiangli.modules.order.entity.Voucher;
import com.xiangli.modules.order.entity.VoucherOrder;
import com.xiangli.modules.order.mapper.PayRecordMapper;
import com.xiangli.modules.order.mapper.SeckillVoucherMapper;
import com.xiangli.modules.order.mapper.VoucherMapper;
import com.xiangli.modules.order.mapper.VoucherOrderMapper;
import com.xiangli.modules.order.service.IVoucherOrderService;
import com.xiangli.modules.order.service.OrderCanceler;
import com.xiangli.modules.order.service.OrderRefunder;
import com.xiangli.modules.order.service.PaymentService;
import com.xiangli.modules.user.dto.UserDTO;
import com.xiangli.modules.user.entity.User;
import com.xiangli.modules.user.mapper.UserMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import jakarta.annotation.Resource;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 订单状态机的集成测试。
 * <p>
 * 跑在独立库 {@code xiangli_test}（由 Flyway 建表）+ 本机 Redis 上，
 * 所有测试数据用固定 id {@code 990001}，每个用例前后自动清理。
 * <p>
 * 覆盖点：
 * <ul>
 *   <li>6 个状态之间的合法/非法迁移；</li>
 *   <li>余额扣减、支付/退款流水；</li>
 *   <li>取消/退款时的库存与已购集合回补；</li>
 *   <li>并发重复支付的幂等（只有一个成功、只扣一次钱）。</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
class OrderStateMachineTest {

    private static final long USER_ID = 990001L;
    private static final long VOUCHER_ID = 990001L;
    private static final long ORDER_ID = 990000000000000001L;
    private static final long PAY_VALUE = 8000L;
    private static final int INITIAL_STOCK = 10;

    /** 用 mock 顶掉 Stream 消费者，避免测试时后台线程去消费真实 stream */
    @MockitoBean
    private VoucherOrderConsumer voucherOrderConsumer;

    @Resource private UserMapper userMapper;
    @Resource private VoucherMapper voucherMapper;
    @Resource private SeckillVoucherMapper seckillVoucherMapper;
    @Resource private VoucherOrderMapper voucherOrderMapper;
    @Resource private PayRecordMapper payRecordMapper;
    @Resource private StringRedisTemplate stringRedisTemplate;

    @Resource private PaymentService paymentService;
    @Resource private OrderCanceler orderCanceler;
    @Resource private OrderRefunder orderRefunder;
    @Resource private IVoucherOrderService voucherOrderService;
    @Resource private IAsyncTaskService tasks;
    @Resource private AsyncTaskMapper taskMapper;

    @BeforeEach
    void setUp() {
        cleanUp();
        userMapper.insert(new User()
                .setId(USER_ID)
                .setPhone("19900000001")
                .setNickName("tester")
                .setIcon("")
                .setBalance(10_000L));
        voucherMapper.insert(new Voucher()
                .setId(VOUCHER_ID)
                .setShopId(1L)
                .setTitle("集成测试券")
                .setPayValue(PAY_VALUE)
                .setActualValue(10_000L)
                .setType(1)
                .setStatus(1));
        seckillVoucherMapper.insert(new SeckillVoucher()
                .setVoucherId(VOUCHER_ID)
                .setStock(INITIAL_STOCK));

        stringRedisTemplate.opsForValue().set(stockKey(), String.valueOf(INITIAL_STOCK));
        stringRedisTemplate.delete(orderedKey());

        UserDTO current = new UserDTO();
        current.setId(USER_ID);
        current.setNickName("tester");
        UserHolder.saveUser(current);
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
        cleanUp();
    }

    // -------------------------------------------------- 支付

    @Test
    @DisplayName("支付成功：状态 1→2、余额扣减、写支付流水")
    void pay_success() {
        givenOrder(VoucherOrder.STATUS_UNPAID);

        Result result = paymentService.pay(ORDER_ID, USER_ID);

        assertTrue(result.getSuccess(), "支付应成功");
        assertEquals(VoucherOrder.STATUS_PAID, orderStatus());
        assertEquals(10_000L - PAY_VALUE, balance());
        assertEquals(1, payRecordCount(PayRecord.DIRECTION_PAY));
    }

    @Test
    @DisplayName("重复支付：第二次拒绝，余额与流水不变（幂等）")
    void pay_twice_is_idempotent() {
        givenOrder(VoucherOrder.STATUS_UNPAID);

        assertTrue(paymentService.pay(ORDER_ID, USER_ID).getSuccess());
        Result second = paymentService.pay(ORDER_ID, USER_ID);

        assertTrue(!second.getSuccess(), "重复支付应被拒绝");
        assertEquals(VoucherOrder.STATUS_PAID, orderStatus());
        assertEquals(10_000L - PAY_VALUE, balance(), "余额只能扣一次");
        assertEquals(1, payRecordCount(PayRecord.DIRECTION_PAY));
    }

    @Test
    @DisplayName("余额不足：拒绝支付，订单仍为待支付，不写流水")
    void pay_insufficient_balance() {
        givenOrder(VoucherOrder.STATUS_UNPAID);
        userMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<User>()
                .set("balance", 100L)
                .eq("id", USER_ID));

        Result result = paymentService.pay(ORDER_ID, USER_ID);

        assertTrue(!result.getSuccess());
        assertTrue(result.getErrorMsg().contains("余额不足"), "应提示余额不足");
        assertEquals(VoucherOrder.STATUS_UNPAID, orderStatus());
        assertEquals(100L, balance());
        assertEquals(0, payRecordCount(PayRecord.DIRECTION_PAY));
    }

    // -------------------------------------------------- 核销

    @Test
    @DisplayName("核销：2→3，写核销时间")
    void use_after_pay() {
        givenOrder(VoucherOrder.STATUS_PAID);

        Result result = voucherOrderService.useOrder(ORDER_ID);

        assertTrue(result.getSuccess());
        assertEquals(VoucherOrder.STATUS_USED, orderStatus());
        assertNotNull(voucherOrderMapper.selectById(ORDER_ID).getUseTime());
    }

    @Test
    @DisplayName("未支付不能核销：1→3 被拒绝")
    void use_before_pay_is_rejected() {
        givenOrder(VoucherOrder.STATUS_UNPAID);

        Result result = voucherOrderService.useOrder(ORDER_ID);

        assertTrue(!result.getSuccess());
        assertEquals(VoucherOrder.STATUS_UNPAID, orderStatus());
    }

    @Test
    @DisplayName("已核销不能退款：2→3 后再申请退款被拒绝")
    void refund_after_use_is_rejected() {
        givenOrder(VoucherOrder.STATUS_PAID);
        assertTrue(voucherOrderService.useOrder(ORDER_ID).getSuccess());

        Result result = voucherOrderService.refundOrder(ORDER_ID);

        assertTrue(!result.getSuccess());
        assertTrue(result.getErrorMsg().contains("未核销"), "应提示只有未核销可退");
        assertEquals(VoucherOrder.STATUS_USED, orderStatus());
    }

    // -------------------------------------------------- 取消与退款

    @Test
    @DisplayName("取消：1→4，库存 +1，并移出已购集合")
    void cancel_restores_stock() {
        givenOrder(VoucherOrder.STATUS_UNPAID);
        stringRedisTemplate.opsForSet().add(orderedKey(), String.valueOf(USER_ID));

        boolean canceled = orderCanceler.cancel(ORDER_ID, "test");

        assertTrue(canceled);
        assertEquals(VoucherOrder.STATUS_CANCELED, orderStatus());
        assertEquals(INITIAL_STOCK + 1, stockInDb());
        assertEquals(String.valueOf(INITIAL_STOCK + 1), stockInRedis());
        assertTrue(!Boolean.TRUE.equals(stringRedisTemplate.opsForSet().isMember(orderedKey(), String.valueOf(USER_ID))),
                "取消后应允许重新抢");
    }

    @Test
    @DisplayName("退款：2→5→6，余额原路退回，库存回补，写退款流水")
    void refund_returns_money_and_stock() {
        givenOrder(VoucherOrder.STATUS_UNPAID);
        assertTrue(paymentService.pay(ORDER_ID, USER_ID).getSuccess());
        assertEquals(10_000L - PAY_VALUE, balance());

        Result applied = voucherOrderService.refundOrder(ORDER_ID);
        assertTrue(applied.getSuccess());
        assertEquals(VoucherOrder.STATUS_REFUNDING, orderStatus());

        assertTrue(orderRefunder.refund(ORDER_ID));
        assertEquals(VoucherOrder.STATUS_REFUNDED, orderStatus());
        assertEquals(10_000L, balance(), "退款后余额恢复");
        assertEquals(INITIAL_STOCK + 1, stockInDb(), "库存回补");
        assertEquals(1, payRecordCount(PayRecord.DIRECTION_REFUND));
    }

    @Test
    @DisplayName("退款幂等：重复执行只入账一次")
    void refund_is_idempotent() {
        givenOrder(VoucherOrder.STATUS_UNPAID);
        assertTrue(paymentService.pay(ORDER_ID, USER_ID).getSuccess());
        assertTrue(voucherOrderService.refundOrder(ORDER_ID).getSuccess());
        assertTrue(orderRefunder.refund(ORDER_ID));

        // 第二次：状态已是「已退款」，直接返回 false，不重复入账
        assertTrue(!orderRefunder.refund(ORDER_ID));
        assertEquals(10_000L, balance());
        assertEquals(1, payRecordCount(PayRecord.DIRECTION_REFUND));
    }

    // -------------------------------------------------- 并发

    @Test
    @DisplayName("并发支付同一订单：只有一个成功，只扣一次钱")
    void concurrent_pay_only_one_wins() throws Exception {
        givenOrder(VoucherOrder.STATUS_UNPAID);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger success = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            pool.execute(() -> {
                try {
                    start.await();
                    if (paymentService.pay(ORDER_ID, USER_ID).getSuccess()) {
                        success.incrementAndGet();
                    }
                } catch (Exception ignored) {
                    // 并发下条件更新失败会抛异常回滚，属于预期
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(20, TimeUnit.SECONDS), "并发任务应在 20 秒内结束");
        pool.shutdownNow();

        assertEquals(1, success.get(), "只能有一个线程支付成功");
        assertEquals(10_000L - PAY_VALUE, balance(), "余额只扣一次");
        assertEquals(1, payRecordCount(PayRecord.DIRECTION_PAY));
    }

    // -------------------------------------------------- 辅助

    private void givenOrder(int status) {
        voucherOrderMapper.insert(new VoucherOrder()
                .setId(ORDER_ID)
                .setUserId(USER_ID)
                .setVoucherId(VOUCHER_ID)
                .setPayType(1)
                .setStatus(status));
    }

    private int orderStatus() {
        return voucherOrderMapper.selectById(ORDER_ID).getStatus();
    }

    private long balance() {
        return userMapper.selectById(USER_ID).getBalance();
    }

    private int stockInDb() {
        return seckillVoucherMapper.selectById(VOUCHER_ID).getStock();
    }

    private String stockInRedis() {
        return stringRedisTemplate.opsForValue().get(stockKey());
    }

    private long payRecordCount(int direction) {
        return payRecordMapper.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<PayRecord>()
                        .eq("order_id", ORDER_ID)
                        .eq("direction", direction));
    }

    private String stockKey() {
        return "seckill:stock:" + VOUCHER_ID;
    }

    private String orderedKey() {
        return "seckill:order:" + VOUCHER_ID;
    }

    @Test
    void refundTaskConflictRollsBackStatus() {
        givenOrder(VoucherOrder.STATUS_PAID);
        assertTrue(tasks.enqueue(RefundOrderHandler.TYPE, "refund:order:" + ORDER_ID,
                String.valueOf(ORDER_ID), java.time.Duration.ofDays(1)));

        assertThrows(IllegalStateException.class, () -> voucherOrderService.refundOrder(ORDER_ID));
        assertEquals(VoucherOrder.STATUS_PAID, voucherOrderMapper.selectById(ORDER_ID).getStatus());
    }

    private void cleanUp() {
        taskMapper.delete(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<AsyncTask>()
                .eq("biz_key", "refund:order:" + ORDER_ID));
        payRecordMapper.delete(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<PayRecord>()
                .eq("order_id", ORDER_ID));
        voucherOrderMapper.deleteById(ORDER_ID);
        seckillVoucherMapper.deleteById(VOUCHER_ID);
        voucherMapper.deleteById(VOUCHER_ID);
        userMapper.deleteById(USER_ID);
        stringRedisTemplate.delete(stockKey());
        stringRedisTemplate.delete(orderedKey());
    }
}
