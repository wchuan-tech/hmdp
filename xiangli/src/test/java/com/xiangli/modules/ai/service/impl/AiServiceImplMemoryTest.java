package com.xiangli.modules.ai.service.impl;

import com.xiangli.modules.ai.dto.ChatReply;
import com.xiangli.modules.ai.memory.AiChatMemory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 记忆写入时机的测试。
 * <p>
 * 只测「什么时候该写、什么时候不该写」这条判断，不启动 Spring 上下文：
 * 降级回复写进记忆会让下一轮模型把「我有点忙」当成自己说过的话，这是必须防住的。
 */
class AiServiceImplMemoryTest {

    private AiChatMemory chatMemory;
    private AiServiceImpl service;

    @BeforeEach
    void setUp() {
        chatMemory = mock(AiChatMemory.class);
        service = new AiServiceImpl();
        ReflectionTestUtils.setField(service, "aiChatMemory", chatMemory);
    }

    @Test
    @DisplayName("成功回答：写一次问答")
    void successful_reply_is_remembered() {
        ChatReply reply = new ChatReply("推荐海底捞", false, List.of(), List.of());

        service.remember(reply, true, "c1", "推荐一家火锅店");

        verify(chatMemory).addTurn("c1", "推荐一家火锅店", "推荐海底捞");
    }

    @Test
    @DisplayName("降级回复：不写记忆")
    void fallback_reply_is_not_remembered() {
        ChatReply reply = new ChatReply("我这会儿有点忙", true, List.of(), List.of());

        service.remember(reply, true, "c1", "推荐一家火锅店");

        verify(chatMemory, never()).addTurn(anyString(), any(), any());
    }

    @Test
    @DisplayName("记忆未开启：即使成功也不写")
    void disabled_memory_does_not_write() {
        ChatReply reply = new ChatReply("推荐海底捞", false, List.of(), List.of());

        service.remember(reply, false, "c1", "推荐一家火锅店");

        verifyNoInteractions(chatMemory);
    }

    @Test
    @DisplayName("用户问题为空：不写")
    void blank_user_text_is_not_remembered() {
        ChatReply reply = new ChatReply("推荐海底捞", false, List.of(), List.of());

        service.remember(reply, true, "c1", "   ");

        verifyNoInteractions(chatMemory);
    }
}
