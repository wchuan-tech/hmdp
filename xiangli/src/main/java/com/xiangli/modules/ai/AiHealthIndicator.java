package com.xiangli.modules.ai;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import jakarta.annotation.Resource;

/**
 * AI 能力健康指示器。
 * <p>
 * 它<b>不</b>调用大模型（那会产生费用、也会拖慢 {@code /actuator/health}），
 * 只报告当前配置形态：{@code live} 表示配了 Key 且可用，{@code fallback} 表示会走兜底文案。
 * <p>
 * 两种情况都是 UP —— 没配 Key 不是故障，是设计上的降级，不应该让健康检查变红。
 */
@Component("ai")
public class AiHealthIndicator implements HealthIndicator {

    @Resource
    private AiProperties aiProperties;

    @Override
    public Health health() {
        boolean usable = aiProperties.usable();
        return Health.up()
                .withDetail("mode", usable ? "live" : "fallback")
                .withDetail("model", aiProperties.getModel())
                .withDetail("enabled", aiProperties.isEnabled())
                .build();
    }
}
