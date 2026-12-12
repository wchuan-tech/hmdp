package com.xiangli.modules.order.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 支付流水。
 * <p>
 * {@code (order_id, direction)} 唯一索引是防重复扣款/重复退款的最后一道闸：
 * 同一笔订单只允许一条支付记录和一条退款记录。
 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_pay_record")
public class PayRecord implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 支付（扣款） */
    public static final int DIRECTION_PAY = 1;
    /** 退款（入账） */
    public static final int DIRECTION_REFUND = 2;

    /** 渠道：余额 */
    public static final int CHANNEL_BALANCE = 1;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long orderId;

    private Long userId;

    /** 金额（分） */
    private Long amount;

    /** 1 支付 2 退款 */
    private Integer direction;

    /** 支付渠道：1 余额 */
    private Integer channel;

    /** 1 成功 2 失败 */
    private Integer status;

    private LocalDateTime createTime;
}
