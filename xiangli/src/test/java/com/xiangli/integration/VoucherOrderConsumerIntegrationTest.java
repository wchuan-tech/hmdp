package com.xiangli.integration;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.xiangli.modules.order.entity.SeckillVoucher;
import com.xiangli.modules.order.entity.Voucher;
import com.xiangli.modules.order.entity.VoucherOrder;
import com.xiangli.modules.order.mapper.SeckillVoucherMapper;
import com.xiangli.modules.order.mapper.VoucherMapper;
import com.xiangli.modules.order.mapper.VoucherOrderMapper;
import com.xiangli.modules.user.entity.User;
import com.xiangli.modules.user.mapper.UserMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;

import jakarta.annotation.Resource;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_LOCK;
import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM;
import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM_DLQ;
import static com.xiangli.modules.order.enums.SeckillKeyEnum.ORDER_STREAM_GROUP;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 消费者可靠性：重复投递幂等、失败重试、重试超限转死信。
 * <p>
 * 用很短的认领间隔（200ms）把「等 30 秒才重试」压缩到秒级；锁等待设为 0，
 * 这样「锁被占住」能稳定制造一次处理失败，而不需要往业务代码里加测试开关。
 */
@Tag("integration")
@TestPropertySource(properties = {
        "xiangli.seckill.consumer-threads=2",
        "xiangli.seckill.batch-size=10",
        "xiangli.seckill.poll-block-seconds=1",
        "xiangli.seckill.retry-backoff-millis=100",
        "xiangli.seckill.lock-wait-seconds=0",
        "xiangli.seckill.claim-min-idle-ms=200",
        "xiangli.seckill.claim-interval-ms=200",
        "xiangli.seckill.max-delivery=2"
})
class VoucherOrderConsumerIntegrationTest extends AbstractIntegrationTest {

    private static final long VOUCHER_ID = 910001L;
    private static final long USER_ID = 91L;
    private static final long ORDER_ID = 991000000000000001L;

    @Resource private StringRedisTemplate redis;
    @Resource private RedissonClient redissonClient;
    @Resource private VoucherOrderMapper orderMapper;
    @Resource private VoucherMapper voucherMapper;
    @Resource private SeckillVoucherMapper seckillVoucherMapper;
    @Resource private UserMapper userMapper;

    @BeforeEach
    void setUp() {
        cleanUp();
        seed();
    }

    @AfterEach
    void tearDown() {
        cleanUp();
    }

    @Test
    @DisplayName("同一条订单消息投递两次：只落一单，两条都被 ACK")
    void duplicate_message_is_idempotent() throws Exception {
        RecordId first = sendOrder(ORDER_ID);
        assertTrue(awaitOrderCount(1, 15_000), "第一条消息应落库");
        assertTrue(awaitRecordGone(first, 10_000));

        // 内容完全相同、recordId 不同：消费者按 (user_id, voucher_id) 判定重复
        RecordId second = sendOrder(ORDER_ID);
        assertTrue(awaitRecordGone(second, 10_000));

        assertEquals(1, orderMapper.selectCount(
                new QueryWrapper<VoucherOrder>().eq("user_id", USER_ID).eq("voucher_id", VOUCHER_ID)),
                "重复投递不能产生第二条订单");
        assertEquals(0, pendingCount(), "两条消息都应被 ACK，PEL 为空");
    }

    @Test
    @DisplayName("处理失败留在 PEL，锁释放后由认领逻辑重试成功")
    void failed_message_is_retried_and_eventually_processed() throws Exception {
        RLock lock = redissonClient.getLock(ORDER_LOCK.key(USER_ID));
        assertTrue(lock.tryLock(1, 60, TimeUnit.SECONDS), "测试需要先占住下单锁");

        RecordId recordId;
        try {
            recordId = sendOrder(ORDER_ID);
            assertTrue(awaitPending(1, 15_000), "锁被占住时消息应留在 PEL 等待重试");
            assertEquals(1, redis.opsForStream().range(ORDER_STREAM.key(),
                    org.springframework.data.domain.Range.closed(recordId.getValue(), recordId.getValue())).size());
            assertEquals(0, orderMapper.selectCount(
                    new QueryWrapper<VoucherOrder>().eq("id", ORDER_ID)), "失败的那次不应落库");
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }

        assertTrue(awaitOrderCount(1, 20_000), "锁释放后应由认领逻辑重试成功");
        assertTrue(awaitRecordGone(recordId, 10_000));
        assertEquals(0, pendingCount(), "重试成功后 PEL 应清空");
    }

    @Test
    @DisplayName("投递次数超过 max-delivery：转死信，原消息删除，不落库")
    void exhausted_retries_go_to_dead_letter_queue() throws Exception {
        RLock lock = redissonClient.getLock(ORDER_LOCK.key(USER_ID));
        assertTrue(lock.tryLock(1, 60, TimeUnit.SECONDS));
        try {
            RecordId recordId = sendOrder(ORDER_ID);
            assertTrue(awaitDlqContains(recordId, 30_000), "超过重试上限的消息应进入死信队列");

            assertEquals(0, orderMapper.selectCount(
                    new QueryWrapper<VoucherOrder>().eq("id", ORDER_ID)), "毒消息不能落库");
            assertTrue(redis.opsForStream().range(ORDER_STREAM.key(),
                    org.springframework.data.domain.Range.closed(recordId.getValue(), recordId.getValue())).isEmpty(),
                    "转死信后原消息应被删除");
            assertEquals(0, pendingCount(), "转死信后 PEL 应清空");
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    // ---------------------------------------------------------------- 辅助

    private RecordId sendOrder(long orderId) {
        Map<String, String> fields = new HashMap<>();
        fields.put("id", String.valueOf(orderId));
        fields.put("userId", String.valueOf(USER_ID));
        fields.put("voucherId", String.valueOf(VOUCHER_ID));
        fields.put("payType", "1");
        fields.put("status", String.valueOf(VoucherOrder.STATUS_UNPAID));
        return redis.opsForStream().add(ORDER_STREAM.key(), fields);
    }

    private boolean awaitOrderCount(int expected, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Long count = orderMapper.selectCount(
                    new QueryWrapper<VoucherOrder>().eq("user_id", USER_ID).eq("voucher_id", VOUCHER_ID));
            if (count != null && count >= expected) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    private boolean awaitPending(int expected, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (pendingCount() >= expected) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    private boolean awaitRecordGone(RecordId recordId, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (redis.opsForStream().range(ORDER_STREAM.key(),
                    org.springframework.data.domain.Range.closed(recordId.getValue(), recordId.getValue())).isEmpty()) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    private boolean awaitDlqContains(RecordId recordId, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            var records = redis.opsForStream()
                    .range(ORDER_STREAM_DLQ.key(),
                            org.springframework.data.domain.Range.unbounded());
            if (records != null) {
                for (MapRecord<String, Object, Object> record : records) {
                    if (recordId.getValue().equals(record.getValue().get("_recordId"))) {
                        return true;
                    }
                }
            }
            Thread.sleep(200);
        }
        return false;
    }

    private int pendingCount() {
        var pending = redis.opsForStream().pending(ORDER_STREAM.key(), ORDER_STREAM_GROUP.key());
        return pending == null ? 0 : (int) pending.getTotalPendingMessages();
    }

    private void seed() {
        User user = new User();
        user.setId(USER_ID);
        user.setPhone("19900000091");
        user.setNickName("u91");
        user.setIcon("");
        user.setBalance(0L);
        userMapper.insert(user);

        Voucher voucher = new Voucher();
        voucher.setId(VOUCHER_ID);
        voucher.setShopId(1L);
        voucher.setTitle("消费者测试券");
        voucher.setPayValue(100L);
        voucher.setActualValue(200L);
        voucher.setType(1);
        voucher.setStatus(1);
        voucherMapper.insert(voucher);

        SeckillVoucher seckill = new SeckillVoucher();
        seckill.setVoucherId(VOUCHER_ID);
        seckill.setStock(5);
        seckillVoucherMapper.insert(seckill);
    }

    private void cleanUp() {
        orderMapper.delete(new QueryWrapper<VoucherOrder>()
                .eq("user_id", USER_ID).eq("voucher_id", VOUCHER_ID));
        seckillVoucherMapper.deleteById(VOUCHER_ID);
        voucherMapper.deleteById(VOUCHER_ID);
        userMapper.deleteById(USER_ID);
    }
}
