package com.xiangli.modules.ai.chat;

import com.xiangli.modules.ai.AiBulkhead;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.agent.AgentLoopFlow;
import com.xiangli.modules.ai.agent.PlanExecuteFlow;
import com.xiangli.modules.ai.dto.ChatReply;
import com.xiangli.modules.ai.memory.AiChatMemory;
import com.xiangli.modules.ai.prompt.AiPromptFactory;
import com.xiangli.modules.ai.retrieval.AiRetrievalService;
import com.xiangli.modules.ai.router.AiIntentRouter;
import com.xiangli.modules.shop.service.IShopService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 记忆写入时机的测试（从旧 {@code AiServiceImplMemoryTest} 迁移过来）。
 * <p>
 * 降级回复写进记忆会让下一轮模型把「我有点忙」当成自己说过的话，这是必须防住的。
 */
class AiChatOrchestratorTest {

    private AiChatMemory chatMemory;
    private AiChatOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        chatMemory = mock(AiChatMemory.class);
        // 构造注入：只有 remember 用到 chatMemory，其余协作者给 mock 即可
        orchestrator = new AiChatOrchestrator(
                mock(AiProperties.class), mock(AiClient.class), mock(IShopService.class),
                mock(AiIntentRouter.class), mock(AgentLoopFlow.class), mock(PlanExecuteFlow.class),
                mock(AiBulkhead.class), chatMemory, mock(AiConversationSupport.class),
                mock(AiRetrievalService.class), mock(AiPromptFactory.class), mock(AiReplyAssembler.class));
    }

    @Test
    @DisplayName("成功回答：写一次问答，并原样返回")
    void successful_reply_is_remembered() {
        ChatReply reply = new ChatReply("推荐海底捞", false, List.of(), List.of());

        ChatReply returned = orchestrator.remember(reply, true, "c1", "推荐一家火锅店");

        assertSame(reply, returned);
        verify(chatMemory).addTurn("c1", "推荐一家火锅店", "推荐海底捞");
    }

    @Test
    @DisplayName("降级回复：不写记忆")
    void fallback_reply_is_not_remembered() {
        ChatReply reply = new ChatReply("我这会儿有点忙", true, List.of(), List.of());

        orchestrator.remember(reply, true, "c1", "推荐一家火锅店");

        verify(chatMemory, never()).addTurn(anyString(), any(), any());
    }

    @Test
    @DisplayName("记忆未开启：即使成功也不写")
    void disabled_memory_does_not_write() {
        orchestrator.remember(new ChatReply("回答", false, List.of(), List.of()), false, "c1", "问题");

        verifyNoInteractions(chatMemory);
    }

    @Test
    @DisplayName("用户问题为空：不写")
    void blank_user_text_is_not_remembered() {
        orchestrator.remember(new ChatReply("回答", false, List.of(), List.of()), true, "c1", "   ");

        verifyNoInteractions(chatMemory);
    }
}
