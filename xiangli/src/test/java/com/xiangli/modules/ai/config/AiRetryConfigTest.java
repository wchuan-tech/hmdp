package com.xiangli.modules.ai.config;

import com.xiangli.modules.ai.AiProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryProperties;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** 校验实际生效的 Spring AI retry 配置与 HTTP 超时绑定，避免“纸面上关掉重试”。 */
class AiRetryConfigTest {

    @Test
    void effective_retry_config_is_single_attempt_with_bounded_backoff() {
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(SpringAiRetryAutoConfiguration.class))
                .run(context -> {
                    assertNotNull(context.getBean(SpringAiRetryProperties.class), "应加载 Spring AI retry 属性");
                    SpringAiRetryProperties properties = context.getBean(SpringAiRetryProperties.class);
                    assertEquals(1, properties.getMaxAttempts(), "必须关闭 Spring AI 隐藏重试，失败直接走既有降级");
                    assertEquals(Duration.ofMillis(500), properties.getBackoff().getInitialInterval());
                    assertEquals(2, properties.getBackoff().getMultiplier());
                    assertEquals(Duration.ofSeconds(2), properties.getBackoff().getMaxInterval());

                    RetryTemplate retry = context.getBean(RetryTemplate.class);
                    java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
                    assertThrows(RuntimeException.class, () -> retry.execute(ctx -> {
                        attempts.incrementAndGet();
                        throw new org.springframework.ai.retry.TransientAiException("HTTP 503 - test");
                    }));
                    assertEquals(1, attempts.get(), "max-attempts=1 时一次失败调用只应尝试一次");
                });
    }

    @Test
    void rest_client_customizer_binds_ai_read_and_connect_timeouts() {
        AiProperties properties = new AiProperties();
        assertEquals(20000, properties.getReadTimeoutMillis(), "默认读超时必须落在 25s agent 预算内");
        assertEquals(5000, properties.getConnectTimeoutMillis());

        RestClient.Builder builder = mock(RestClient.Builder.class);
        RestClientCustomizer customizer = new AiHttpClientConfig().aiRestClientTimeoutCustomizer(properties);
        customizer.customize(builder);

        ArgumentCaptor<ClientHttpRequestFactory> factory = ArgumentCaptor.forClass(ClientHttpRequestFactory.class);
        verify(builder).requestFactory(factory.capture());
        SimpleClientHttpRequestFactory simple = (SimpleClientHttpRequestFactory) factory.getValue();
        assertEquals(20000, ReflectionTestUtils.getField(simple, "readTimeout"));
        assertEquals(5000, ReflectionTestUtils.getField(simple, "connectTimeout"));
    }
}
