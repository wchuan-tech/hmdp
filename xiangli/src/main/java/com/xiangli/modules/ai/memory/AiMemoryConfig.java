package com.xiangli.modules.ai.memory;

import com.xiangli.modules.ai.AiProperties;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 会话记忆的存储装配。
 * <p>
 * 单独放在配置类里，是为了让「存哪里」成为可替换的 bean：
 * 换成 Redis/JDBC 时新增一个 {@link ChatMemoryRepository} 实现即可，
 * {@link AiChatMemory} 与业务代码都不用改。
 * <p>
 * Spring AI 的 {@code ChatMemoryAutoConfiguration} 自带一个无界的内存仓库，
 * 它是 {@code @ConditionalOnMissingBean}，所以这里声明后会自动让位。
 */
@Configuration
public class AiMemoryConfig {

    @Bean
    public ChatMemoryRepository aiChatMemoryRepository(AiProperties properties) {
        // 容量来自配置：默认 1000 个会话，LRU 淘汰，避免无界增长
        return new LruChatMemoryRepository(properties.getMemory().getMaxConversations());
    }
}
