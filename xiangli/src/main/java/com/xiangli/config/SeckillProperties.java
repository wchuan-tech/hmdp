package com.xiangli.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 秒杀相关的运行期调参。
 * <p>
 * 这些是“性能参数”而不是“名字常量”，所以不放进 {@link com.xiangli.modules.order.enums.SeckillKeyEnum}：
 * key 是封闭集合（可枚举、可遍历），参数是可调的外部配置（改完不用重新打包）。
 * <p>
 * 配置项见 application.yaml 的 {@code xiangli.seckill} 前缀，不配则用下面的默认值。
 * @author WChuan
 */
@Data
@Component
@ConfigurationProperties(prefix = "xiangli.seckill")
public class SeckillProperties {

    /** 消费线程数，同时是一台实例注册到消费组的消费者数量 */
    private int consumerThreads = 4;

    /** 达到积压上限时拒绝新预扣，绝不裁掉尚未处理的订单。 */
    private long maxStreamLength = 50000;

    /** 一次最多拉多少条，提高单次网络往返的吞吐 */
    private int batchSize = 10;

    /** 阻塞读等待秒数，同时也是停机响应的最大延迟 */
    private long pollBlockSeconds = 1L;

    /** 拉取失败 / 恢复 pending 失败后的退避毫秒数 */
    private long retryBackoffMillis = 1000L;

    /** 抢下单分布式锁的等待秒数 */
    private long lockWaitSeconds = 3L;

    /**
     * 认领「空闲超时」Pending 消息的最小空闲毫秒数。
     * <p>
     * 消息被投递给某个消费者后迟迟没 ACK（消费线程挂了、数据库超时），
     * 空闲超过这个时长才会被其它消费者认领重试。
     * 太小会让正常处理中的消息被抢走（重复处理），太大则故障恢复变慢。
     */
    private long claimMinIdleMs = 30_000L;

    /** 消费者多久顺带做一次认领（毫秒），不单独起线程 */
    private long claimIntervalMs = 10_000L;

    /** 单次扫描 / 认领的最大条数 */
    private int claimBatchSize = 50;

    /** 同一条消息最多投递几次，超过就转死信，不再无限重试 */
    private int maxDelivery = 5;
}
