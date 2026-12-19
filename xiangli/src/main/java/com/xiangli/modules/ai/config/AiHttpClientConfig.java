package com.xiangli.modules.ai.config;

import com.xiangli.modules.ai.AiProperties;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;

import java.time.Duration;

/**
 * 把 {@code xiangli.ai.connect-timeout-millis / read-timeout-millis} 真正绑定到
 * Spring AI OpenAI 客户端使用的 Boot {@code RestClient.Builder}。
 * <p>
 * 此前这两个配置只存在于 {@link AiProperties}，ChatClient 走 Spring AI 自动配置时并未应用，
 * 导致重试预算公式没有真实的单次调用上界。amap / embedding 自建 RestClient，不受本定制器影响。
 */
@Configuration(proxyBeanMethods = false)
public class AiHttpClientConfig {

    @Bean
    public RestClientCustomizer aiRestClientTimeoutCustomizer(AiProperties properties) {
        return builder -> {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(Duration.ofMillis(Math.max(1_000, properties.getConnectTimeoutMillis())));
            factory.setReadTimeout(Duration.ofMillis(Math.max(1_000, properties.getReadTimeoutMillis())));
            builder.requestFactory(factory);
        };
    }
}
