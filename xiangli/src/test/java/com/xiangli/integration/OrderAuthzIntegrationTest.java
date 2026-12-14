package com.xiangli.integration;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.xiangli.common.context.UserHolder;
import com.xiangli.common.result.Result;
import com.xiangli.modules.order.entity.SeckillVoucher;
import com.xiangli.modules.order.entity.Voucher;
import com.xiangli.modules.order.entity.VoucherOrder;
import com.xiangli.modules.order.mapper.SeckillVoucherMapper;
import com.xiangli.modules.order.mapper.VoucherMapper;
import com.xiangli.modules.order.mapper.VoucherOrderMapper;
import com.xiangli.modules.order.service.IVoucherOrderService;
import com.xiangli.modules.user.dto.UserDTO;
import com.xiangli.modules.user.entity.User;
import com.xiangli.modules.user.mapper.UserMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import jakarta.annotation.Resource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 越权读订单：用户 A 不能读用户 B 的订单。
 * <p>
 * 注意当前 API 契约：全局返回体是 {@code Result}，越权时 HTTP 仍是 200，
 * 但 {@code success=false} 且文案为「订单不存在」。所以断言落在
 * **不允许成功返回、且不能泄露订单内容**，而不是 HTTP 403。
 */
@Tag("integration")
class OrderAuthzIntegrationTest extends AbstractIntegrationTest {

    private static final long VOUCHER_ID = 900010L;
    private static final long ORDER_ID = 960000000000000001L;

    @Resource private IVoucherOrderService voucherOrderService;
    @Resource private VoucherOrderMapper orderMapper;
    @Resource private VoucherMapper voucherMapper;
    @Resource private SeckillVoucherMapper seckillVoucherMapper;
    @Resource private UserMapper userMapper;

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
    @DisplayName("用户 A 读用户 B 的订单：被拒绝，返回里不含订单数据")
    void cannot_read_other_users_order() {
        seedUser(2L);
        seedVoucher();
        VoucherOrder order = new VoucherOrder();
        order.setId(ORDER_ID);
        order.setUserId(2L);
        order.setVoucherId(VOUCHER_ID);
        order.setPayType(1);
        order.setStatus(VoucherOrder.STATUS_UNPAID);
        orderMapper.insert(order);

        UserHolder.saveUser(userDto(1L));
        assertFalse(voucherOrderService.cancelOrder(ORDER_ID).getSuccess());
        assertEquals("订单不存在", voucherOrderService.useOrder(ORDER_ID).getErrorMsg());
        assertEquals("订单不存在", voucherOrderService.refundOrder(ORDER_ID).getErrorMsg());
        assertEquals(VoucherOrder.STATUS_UNPAID, orderMapper.selectById(ORDER_ID).getStatus());
        Result result = voucherOrderService.queryOrder(ORDER_ID);

        assertFalse(Boolean.TRUE.equals(result.getSuccess()), "越权读取不能成功");
        assertEquals("订单不存在", result.getErrorMsg(), "不能暴露「订单存在但不属于你」");
        assertTrue(result.getData() == null, "失败响应不能带订单数据");
    }

    @Test
    @DisplayName("本人读自己的订单：可以拿到数据")
    void can_read_own_order() {
        seedUser(2L);
        seedVoucher();
        VoucherOrder order = new VoucherOrder();
        order.setId(ORDER_ID);
        order.setUserId(2L);
        order.setVoucherId(VOUCHER_ID);
        order.setPayType(1);
        order.setStatus(VoucherOrder.STATUS_UNPAID);
        orderMapper.insert(order);

        UserHolder.saveUser(userDto(2L));
        Result result = voucherOrderService.queryOrder(ORDER_ID);

        assertTrue(Boolean.TRUE.equals(result.getSuccess()));
        assertNotEquals(null, result.getData());
    }

    private UserDTO userDto(long id) {
        UserDTO dto = new UserDTO();
        dto.setId(id);
        dto.setNickName("u" + id);
        return dto;
    }

    private void seedUser(long id) {
        User user = new User();
        user.setId(id);
        user.setPhone("1990000" + id);
        user.setNickName("u" + id);
        user.setIcon("");
        user.setBalance(0L);
        userMapper.insert(user);
    }

    private void seedVoucher() {
        Voucher voucher = new Voucher();
        voucher.setId(VOUCHER_ID);
        voucher.setShopId(1L);
        voucher.setTitle("越权测试券");
        voucher.setPayValue(100L);
        voucher.setActualValue(200L);
        voucher.setType(1);
        voucher.setStatus(1);
        voucherMapper.insert(voucher);

        SeckillVoucher seckill = new SeckillVoucher();
        seckill.setVoucherId(VOUCHER_ID);
        seckill.setStock(10);
        seckillVoucherMapper.insert(seckill);
    }

    private void cleanUp() {
        orderMapper.deleteById(ORDER_ID);
        seckillVoucherMapper.deleteById(VOUCHER_ID);
        voucherMapper.deleteById(VOUCHER_ID);
        userMapper.delete(new QueryWrapper<User>().in("id", 1L, 2L));
    }
}
