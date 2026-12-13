package com.xiangli.integration;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.xiangli.modules.order.entity.PayRecord;
import com.xiangli.modules.order.entity.SeckillVoucher;
import com.xiangli.modules.order.entity.Voucher;
import com.xiangli.modules.order.entity.VoucherOrder;
import com.xiangli.modules.order.mapper.PayRecordMapper;
import com.xiangli.modules.order.mapper.SeckillVoucherMapper;
import com.xiangli.modules.order.mapper.VoucherMapper;
import com.xiangli.modules.order.mapper.VoucherOrderMapper;
import com.xiangli.modules.order.service.OrderCanceler;
import com.xiangli.modules.order.service.PaymentService;
import com.xiangli.modules.user.entity.User;
import com.xiangli.modules.user.mapper.UserMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import jakarta.annotation.Resource;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 取消与支付的竞态：同一张待支付订单，取消与支付同时发生。
 * <p>
 * 不假设谁赢——两个操作都是「条件更新」，谁先拿到行锁谁赢。
 * 断言的是**所有可能的终态都必须自洽**：只有一个终态、钱和库存只动一次。
 */
@Tag("integration")
class OrderRaceIntegrationTest extends AbstractIntegrationTest {

    private static final long VOUCHER_ID = 900020L;
    private static final long ORDER_ID = 970000000000000001L;
    private static final long USER_ID = 1L;
    private static final int INITIAL_STOCK = 5;
    private static final long BALANCE = 10_000L;
    private static final long PAY_VALUE = 8_000L;
    private static final int ROUNDS = 5;

    @Resource private PaymentService paymentService;
    @Resource private OrderCanceler orderCanceler;
    @Resource private VoucherOrderMapper orderMapper;
    @Resource private PayRecordMapper payRecordMapper;
    @Resource private VoucherMapper voucherMapper;
    @Resource private SeckillVoucherMapper seckillVoucherMapper;
    @Resource private UserMapper userMapper;
    @Resource private StringRedisTemplate redis;

    @BeforeEach
    void setUp() {
        cleanUp();
    }

    @AfterEach
    void tearDown() {
        cleanUp();
    }

    @Test
    @DisplayName("支付与取消并发：只产生一个终态，余额与库存各只动一次")
    void pay_and_cancel_race_keeps_single_terminal_state() throws Exception {
        // 跑多轮：单轮可能总是一方先赢，多轮更容易覆盖两种结果
        for (int round = 1; round <= ROUNDS; round++) {
            cleanUp();
            seed();

            AtomicBoolean paySuccess = new AtomicBoolean();
            AtomicBoolean cancelSuccess = new AtomicBoolean();
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(2);

            Thread payer = new Thread(() -> {
                try {
                    start.await();
                    paySuccess.set(Boolean.TRUE.equals(paymentService.pay(ORDER_ID, USER_ID).getSuccess()));
                } catch (Exception ignored) {
                } finally {
                    done.countDown();
                }
            }, "pay-" + round);

            Thread canceler = new Thread(() -> {
                try {
                    start.await();
                    cancelSuccess.set(orderCanceler.cancel(ORDER_ID, "竞态测试"));
                } catch (Exception ignored) {
                } finally {
                    done.countDown();
                }
            }, "cancel-" + round);

            payer.start();
            canceler.start();
            start.countDown();
            assertTrue(done.await(30, TimeUnit.SECONDS), "第 " + round + " 轮任务超时");

            int status = orderMapper.selectById(ORDER_ID).getStatus();
            long payRecords = payRecordMapper.selectCount(
                    new QueryWrapper<PayRecord>().eq("order_id", ORDER_ID).eq("direction", PayRecord.DIRECTION_PAY));
            long balance = userMapper.selectById(USER_ID).getBalance();
            int dbStock = seckillVoucherMapper.selectById(VOUCHER_ID).getStock();
            String redisStock = redis.opsForValue().get("seckill:stock:" + VOUCHER_ID);

            if (status == VoucherOrder.STATUS_PAID) {
                assertTrue(paySuccess.get(), "第 " + round + " 轮：状态是已支付，支付应成功");
                assertFalse(cancelSuccess.get(), "第 " + round + " 轮：支付赢了，取消应失败");
                assertEquals(1, payRecords, "第 " + round + " 轮：支付流水只能有 1 条");
                assertEquals(BALANCE - PAY_VALUE, balance, "第 " + round + " 轮：余额只扣一次");
                assertEquals(INITIAL_STOCK, dbStock, "第 " + round + " 轮：支付不改变库存");
            } else if (status == VoucherOrder.STATUS_CANCELED) {
                assertFalse(paySuccess.get(), "第 " + round + " 轮：状态是已取消，支付应失败");
                assertTrue(cancelSuccess.get(), "第 " + round + " 轮：取消应成功");
                assertEquals(0, payRecords, "第 " + round + " 轮：没支付就不该有支付流水");
                assertEquals(BALANCE, balance, "第 " + round + " 轮：取消不能扣钱");
                assertEquals(INITIAL_STOCK + 1, dbStock, "第 " + round + " 轮：取消只回补一次库存");
            } else {
                fail("第 " + round + " 轮：出现了非终态 " + status);
            }
            assertEquals(String.valueOf(dbStock), redisStock, "第 " + round + " 轮：Redis 库存应与 DB 一致");
        }
    }

    // ---------------------------------------------------------------- 辅助

    private void seed() {
        User user = new User();
        user.setId(USER_ID);
        user.setPhone("19900000001");
        user.setNickName("u1");
        user.setIcon("");
        user.setBalance(BALANCE);
        userMapper.insert(user);

        Voucher voucher = new Voucher();
        voucher.setId(VOUCHER_ID);
        voucher.setShopId(1L);
        voucher.setTitle("竞态测试券");
        voucher.setPayValue(PAY_VALUE);
        voucher.setActualValue(10_000L);
        voucher.setType(1);
        voucher.setStatus(1);
        voucherMapper.insert(voucher);

        SeckillVoucher seckill = new SeckillVoucher();
        seckill.setVoucherId(VOUCHER_ID);
        seckill.setStock(INITIAL_STOCK);
        seckillVoucherMapper.insert(seckill);
        redis.opsForValue().set("seckill:stock:" + VOUCHER_ID, String.valueOf(INITIAL_STOCK));

        VoucherOrder order = new VoucherOrder();
        order.setId(ORDER_ID);
        order.setUserId(USER_ID);
        order.setVoucherId(VOUCHER_ID);
        order.setPayType(1);
        order.setStatus(VoucherOrder.STATUS_UNPAID);
        orderMapper.insert(order);
    }

    private void cleanUp() {
        payRecordMapper.delete(new QueryWrapper<PayRecord>().eq("order_id", ORDER_ID));
        orderMapper.deleteById(ORDER_ID);
        seckillVoucherMapper.deleteById(VOUCHER_ID);
        voucherMapper.deleteById(VOUCHER_ID);
        userMapper.deleteById(USER_ID);
        redis.delete("seckill:stock:" + VOUCHER_ID);
        redis.delete("seckill:order:" + VOUCHER_ID);
    }
}
