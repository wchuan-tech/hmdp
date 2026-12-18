package com.xiangli.modules.ai.memory;

import com.xiangli.modules.ai.AiProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.fasterxml.jackson.databind.ObjectMapper;

/** 原文与会话摘要使用同一有界存储。 */
@Configuration
public class AiMemoryConfig {

    @Bean
    @ConditionalOnProperty(prefix = "xiangli.ai.memory", name = "store", havingValue = "lru", matchIfMissing = true)
    public LruChatMemoryRepository aiChatMemoryRepository(AiProperties properties) {
        // 容量来自配置：默认 1000 个会话，LRU 淘汰，避免无界增长
        return new LruChatMemoryRepository(properties.getMemory().getMaxConversations());
    }

    @Bean
    @ConditionalOnProperty(prefix = "xiangli.ai.memory", name = "store", havingValue = "redis")
    public RedisChatMemoryRepository aiRedisChatMemoryRepository(StringRedisTemplate redis, ObjectMapper mapper,
                                                                 AiProperties properties) {
        return new RedisChatMemoryRepository(redis, mapper, properties.getMemory().getMaxConversations(),
                properties.getMemory().getTtlDays());
    }
}
