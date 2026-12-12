package com.xiangli.modules.ai.agent;

import io.micrometer.observation.ObservationRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 用自定义的 {@link ToolCallingManager} 覆盖框架默认实现。
 * <p>
 * Spring AI 的 {@code ToolCallingAutoConfiguration.toolCallingManager} 带
 * {@code @ConditionalOnMissingBean}，所以这里声明之后默认实现会让位，
 * {@code OpenAiChatModel} 构造时注入的就是我们这层装饰器。
 * <p>
 * 委托对象按默认实现的同样方式手工构建（resolver + 异常处理器 + observation），
 * 避免出现「我们的 manager 又依赖默认 manager」的循环。
 */
@Slf4j
@Configuration
public class AiToolCallingConfig {

    @Bean
    public ToolCallingManager tracedToolCallingManager(
            ToolCallbackResolver toolCallbackResolver,
            ToolExecutionExceptionProcessor toolExecutionExceptionProcessor,
            ObjectProvider<ObservationRegistry> observationRegistry) {
        ToolCallingManager delegate = ToolCallingManager.builder()
                .observationRegistry(observationRegistry.getIfUnique(() -> ObservationRegistry.NOOP))
                .toolCallbackResolver(toolCallbackResolver)
                .toolExecutionExceptionProcessor(toolExecutionExceptionProcessor)
                .build();
        log.info("工具循环由框架驱动：已注册 TracedToolCallingManager");
        return new TracedToolCallingManager(delegate);
    }
}
