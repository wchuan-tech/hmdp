package com.xiangli.integration;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.xiangli.common.context.UserHolder;
import com.xiangli.config.SeckillProperties;
import com.xiangli.common.result.Result;
import com.xiangli.modules.order.entity.SeckillVoucher;
import com.xiangli.modules.order.entity.Voucher;
import com.xiangli.modules.order.entity.VoucherOrder;
import com.xiangli.modules.order.mapper.SeckillVoucherMapper;
import com.xiangli.modules.order.mapper.VoucherMapper;
import com.xiangli.modules.order.mapper.VoucherOrderMapper;
import com.xiangli.modules.order.service.IVoucherOrderService;
import com.xiangli.modules.order.service.OrderRefunder;
import org.springframework.dao.DuplicateKeyException;
import com.xiangli.modules.user.dto.UserDTO;
import com.xiangli.modules.user.entity.User;
import com.xiangli.modules.user.mapper.UserMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 秒杀并发安全：不超卖、一人一单。
 * <p>
 * 走的是真实链路：Lua 扣库存 → Redis Stream → 消费者落库，
 * 所以断言要等消费完成（轮询订单数），不能假设接口返回时 DB 已经有数据。
 */
@Tag("integration")
class SeckillIntegrationTest extends AbstractIntegrationTest {

    private static final long VOUCHER_OVERSELL = 900001L;
    private static final long VOUCHER_ONE_PER_USER = 900002L;
    private static final int USER_COUNT = 200;

    @Resource private IVoucherOrderService voucherOrderService;
    @Resource private SeckillProperties properties;
    @Resource private OrderRefunder refunder;
    @Resource private VoucherOrderMapper orderMapper;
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
        UserHolder.removeUser();
        cleanUp();
    }

    @Test
    @DisplayName("库存 100、200 个用户并发抢：成功订单数 = 100，库存归零，不出现负数")
    void concurrent_seckill_does_not_oversell() throws Exception {
        int stock = 100;
        seedVoucher(VOUCHER_OVERSELL, stock);
        seedUsers(USER_COUNT);

        int threads = USER_COUNT;
        AtomicInteger success = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(64);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            long userId = i + 1;
            pool.execute(() -> {
                try {
                    start.await();
                    UserHolder.saveUser(userDto(userId));
                    Result result = voucherOrderService.seckillVoucher(VOUCHER_OVERSELL);
                    if (Boolean.TRUE.equals(result.getSuccess())) {
                        success.incrementAndGet();
                    }
                } catch (Exception ignored) {
                    // 并发下的失败已经由返回值统计，这里不额外断言
                } finally {
                    UserHolder.removeUser();
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(60, TimeUnit.SECONDS), "并发任务应在 60 秒内结束");
        pool.shutdownNow();

        long orders = awaitOrders(VOUCHER_OVERSELL, stock, 60);

        assertEquals(stock, success.get(), "接口层成功次数应等于库存");
        assertEquals(stock, orders, "落库订单数应等于库存");
        assertEquals("0", redis.opsForValue().get("seckill:stock:" + VOUCHER_OVERSELL), "Redis 库存应为 0");
        assertEquals(0, seckillVoucherMapper.selectById(VOUCHER_OVERSELL).getStock(), "DB 库存应为 0");
        assertTrue(orderMapper.selectCount(new QueryWrapper<VoucherOrder>()
                .eq("voucher_id", VOUCHER_OVERSELL)) <= stock, "订单数不允许超过库存");
    }

    @Test
    @DisplayName("同一用户并发抢 10 次：只成功 1 次，DB 只有 1 条订单")
    void one_user_can_only_buy_once() throws Exception {
        int stock = 10;
        seedVoucher(VOUCHER_ONE_PER_USER, stock);
        seedUsers(1);

        int threads = 10;
        AtomicInteger success = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            pool.execute(() -> {
                try {
                    start.await();
                    UserHolder.saveUser(userDto(1L));
                    Result result = voucherOrderService.seckillVoucher(VOUCHER_ONE_PER_USER);
                    if (Boolean.TRUE.equals(result.getSuccess())) {
                        success.incrementAndGet();
                    }
                } catch (Exception ignored) {
                } finally {
                    UserHolder.removeUser();
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS));
        pool.shutdownNow();

        long orders = awaitOrders(VOUCHER_ONE_PER_USER, 1, 30);

        assertEquals(1, success.get(), "同一用户只能成功一次");
        assertEquals(1, orders, "DB 中该用户只能有 1 条订单");
    }

    @Test
    @DisplayName("连续取消再抢保留历史，旧消息重放不扣库存，新订单仍受唯一索引保护")
    void canRepurchaseAfterRepeatedCancellations() throws Exception {
        seedVoucher(VOUCHER_ONE_PER_USER, 2);
        seedUsers(1);
        UserHolder.saveUser(userDto(1L));
        for (int n = 1; n <= 2; n++) {
            VoucherOrder order = buyAndWait(n);
            assertTrue(voucherOrderService.cancelOrder(order.getId()).getSuccess());
            voucherOrderService.createVoucherOrder(order);
            assertEquals(VoucherOrder.STATUS_CANCELED, orderMapper.selectById(order.getId()).getStatus());
            assertStock(2);
        }
        VoucherOrder latest = buyAndWait(3);
        assertFalse(voucherOrderService.seckillVoucher(VOUCHER_ONE_PER_USER).getSuccess());
        assertThrows(DuplicateKeyException.class, () -> orderMapper.insert(new VoucherOrder()
                .setId(latest.getId() + 1).setUserId(1L).setVoucherId(VOUCHER_ONE_PER_USER)
                .setStatus(VoucherOrder.STATUS_UNPAID)));
        assertStock(1);
    }

    @Test
    @DisplayName("退款中不能再抢，退款完成后允许重新下单")
    void canRepurchaseOnlyAfterRefundCompletes() throws Exception {
        seedVoucher(VOUCHER_ONE_PER_USER, 2);
        seedUsers(1);
        userMapper.updateById(new User().setId(1L).setBalance(10000L));
        UserHolder.saveUser(userDto(1L));
        VoucherOrder original = buyAndWait(1);
        assertTrue(voucherOrderService.payOrder(original.getId()).getSuccess());
        assertTrue(voucherOrderService.refundOrder(original.getId()).getSuccess());
        assertFalse(voucherOrderService.seckillVoucher(VOUCHER_ONE_PER_USER).getSuccess());
        assertTrue(refunder.refund(original.getId()));
        assertStock(2);
        buyAndWait(2);
        assertEquals(VoucherOrder.STATUS_REFUNDED, orderMapper.selectById(original.getId()).getStatus());
        assertStock(1);
    }

    private VoucherOrder buyAndWait(int expected) throws InterruptedException {
        Result result = voucherOrderService.seckillVoucher(VOUCHER_ONE_PER_USER);
        assertTrue(result.getSuccess(), result.getErrorMsg());
        assertEquals(expected, awaitOrders(VOUCHER_ONE_PER_USER, expected, 10));
        VoucherOrder order = orderMapper.selectById(Long.valueOf(result.getData().toString()));
        assertEquals(VoucherOrder.STATUS_UNPAID, order.getStatus());
        return order;
    }

    private void assertStock(int expected) {
        assertEquals(expected, seckillVoucherMapper.selectById(VOUCHER_ONE_PER_USER).getStock());
        assertEquals(String.valueOf(expected), redis.opsForValue().get("seckill:stock:" + VOUCHER_ONE_PER_USER));
    }

    @Test
    void backlogLimitRejectsBeforeStockOrMembershipChanges() {
        seedVoucher(VOUCHER_ONE_PER_USER, 2);
        UserHolder.saveUser(userDto(1L));
        long limit = properties.getMaxStreamLength();
        try {
            properties.setMaxStreamLength(0);
            Result result = voucherOrderService.seckillVoucher(VOUCHER_ONE_PER_USER);
            assertFalse(result.getSuccess());
            assertEquals("订单处理繁忙，请稍后重试", result.getErrorMsg());
            assertStock(2);
            assertFalse(redis.opsForSet().isMember("seckill:order:" + VOUCHER_ONE_PER_USER, "1"));
        } finally {
            properties.setMaxStreamLength(limit);
        }
    }

    // ---------------------------------------------------------------- 辅助

    private UserDTO userDto(long id) {
        UserDTO dto = new UserDTO();
        dto.setId(id);
        dto.setNickName("u" + id);
        return dto;
    }

    private void seedVoucher(long voucherId, int stock) {
        Voucher voucher = new Voucher();
        voucher.setId(voucherId);
        voucher.setShopId(1L);
        voucher.setTitle("集成测试券" + voucherId);
        voucher.setPayValue(8000L);
        voucher.setActualValue(10_000L);
        voucher.setType(1);
        voucher.setStatus(1);
        voucherMapper.insert(voucher);

        SeckillVoucher seckill = new SeckillVoucher();
        seckill.setVoucherId(voucherId);
        seckill.setStock(stock);
        seckillVoucherMapper.insert(seckill);

        redis.opsForValue().set("seckill:stock:" + voucherId, String.valueOf(stock));
        redis.delete("seckill:order:" + voucherId);
    }

    private void seedUsers(int count) {
        for (long id = 1; id <= count; id++) {
            User user = new User();
            user.setId(id);
            user.setPhone(String.format("199%08d", id));
            user.setNickName("u" + id);
            user.setIcon("");
            user.setBalance(0L);
            userMapper.insert(user);
        }
    }

    /** 等消费者把订单写完（Redis Stream 是异步落库） */
    private long awaitOrders(long voucherId, int expected, int timeoutSeconds) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
        long count = 0;
        while (System.currentTimeMillis() < deadline) {
            count = orderMapper.selectCount(new QueryWrapper<VoucherOrder>().eq("voucher_id", voucherId));
            if (count >= expected) {
                // 再多等一拍，确认没有继续插入（超卖会在这里暴露）
                Thread.sleep(300);
                count = orderMapper.selectCount(new QueryWrapper<VoucherOrder>().eq("voucher_id", voucherId));
                return count;
            }
            Thread.sleep(100);
        }
        return count;
    }

    private void cleanUp() {
        List<Long> vouchers = List.of(VOUCHER_OVERSELL, VOUCHER_ONE_PER_USER);
        orderMapper.delete(new QueryWrapper<VoucherOrder>().in("voucher_id", vouchers));
        seckillVoucherMapper.delete(new QueryWrapper<SeckillVoucher>().in("voucher_id", vouchers));
        voucherMapper.delete(new QueryWrapper<Voucher>().in("id", vouchers));
        List<Long> userIds = new ArrayList<>();
        for (long id = 1; id <= USER_COUNT; id++) {
            userIds.add(id);
        }
        userMapper.delete(new QueryWrapper<User>().in("id", userIds));
        redis.delete(List.of(
                "seckill:stock:" + VOUCHER_OVERSELL,
                "seckill:order:" + VOUCHER_OVERSELL,
                "seckill:stock:" + VOUCHER_ONE_PER_USER,
                "seckill:order:" + VOUCHER_ONE_PER_USER));
    }
}
