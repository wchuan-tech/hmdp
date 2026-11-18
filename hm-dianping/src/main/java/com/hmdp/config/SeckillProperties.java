package com.hmdp.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 秒杀相关的运行期调参。
 * <p>
 * 这些是“性能参数”而不是“名字常量”，所以不放进 {@link com.hmdp.enums.SeckillKeyEnum}：
 * key 是封闭集合（可枚举、可遍历），参数是可调的外部配置（改完不用重新打包）。
 * <p>
 * 配置项见 application.yaml 的 {@code hmdp.seckill} 前缀，不配则用下面的默认值。
 */
@Data
@Component
@ConfigurationProperties(prefix = "hmdp.seckill")
public class SeckillProperties {

    /** 消费线程数，同时是一台实例注册到消费组的消费者数量 */
    private int consumerThreads = 4;

    /** 一次最多拉多少条，提高单次网络往返的吞吐 */
    private int batchSize = 10;

    /** 阻塞读等待秒数，同时也是停机响应的最大延迟 */
    private long pollBlockSeconds = 1L;

    /** 拉取失败 / 恢复 pending 失败后的退避毫秒数 */
    private long retryBackoffMillis = 1000L;

    /** 抢下单分布式锁的等待秒数 */
    private long lockWaitSeconds = 3L;

    /** Pending-List 巡检间隔（毫秒）：多久回捞一次“已投递但未 ACK”的消息 */
    private long pendingScanIntervalMs = 60_000L;
}
