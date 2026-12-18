package com.xiangli.modules.ai.chat;

import com.xiangli.modules.ai.AiBulkhead;
import com.xiangli.modules.ai.AiErrorCodes;
import com.xiangli.modules.ai.AiException;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.context.HistoryCompactor;
import com.xiangli.modules.ai.context.TokenEstimator;
import com.xiangli.modules.ai.agent.AgentLoopFlow;
import com.xiangli.modules.ai.agent.FlowResult;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.dto.ChatReply;
import com.xiangli.modules.ai.memory.AiChatMemory;
import com.xiangli.modules.ai.prompt.AiPromptFactory;
import com.xiangli.modules.ai.retrieval.AiRetrievalService;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.service.IShopService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * L4 编排测试：没有路由，只有一条 Agent 路径。
 * <p>
 * {@code route} 是事后标签——按实际工具调用次数反推，不再是事前决策。
 */
class AiChatOrchestratorTest {

    private AiProperties properties;
    private final AiClient client = mock(AiClient.class);
    private HistoryCompactor compactor;
    private AgentLoopFlow agentLoopFlow;
    private AiBulkhead bulkhead;
    private AiChatMemory chatMemory;
    private AiConversationSupport conversation;
    private AiRetrievalService retrieval;
    private AiPromptFactory promptFactory;
    private AiChatOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        properties = new AiProperties();
        properties.setApiKey("test-key");

        agentLoopFlow = mock(AgentLoopFlow.class);
        bulkhead = mock(AiBulkhead.class);
        when(bulkhead.tryAcquire()).thenReturn(true);
        when(bulkhead.active()).thenReturn(1);
        when(bulkhead.maxConcurrent()).thenReturn(16);

        conversation = mock(AiConversationSupport.class);
        when(conversation.sanitize(anyList())).thenReturn(List.of(new ChatMessage("user", "你好")));

        retrieval = mock(AiRetrievalService.class);
        when(retrieval.retrieve(anyList(), any(), nullable(Long.class)))
                .thenReturn(new AiRetrievalService.Result(List.of(), false, null));

        promptFactory = mock(AiPromptFactory.class);
        when(promptFactory.buildChatSystem(nullable(Shop.class), anyList(), anyBoolean(),
                nullable(String.class))).thenReturn("system");

        chatMemory = mock(AiChatMemory.class);
        compactor = new HistoryCompactor(properties, new TokenEstimator(), chatMemory, client);
        orchestrator = new AiChatOrchestrator(properties, mock(IShopService.class), agentLoopFlow,
                bulkhead, chatMemory, conversation, retrieval, promptFactory, new AiReplyAssembler(), compactor);
    }

    @Test
    @DisplayName("空消息：直接返回问候，不碰 Agent")
    void empty_messages_return_greeting() {
        when(conversation.sanitize(anyList())).thenReturn(List.of());

        ChatReply reply = orchestrator.chat(List.of(), null, null, null);

        assertTrue(reply.reply().contains("我是巷里的探店助手"));
        assertEquals("SIMPLE", reply.route());
        assertEquals(0, reply.steps().size());
        verify(agentLoopFlow, never()).run(anyList(), anyString());
    }

    @Test
    @DisplayName("没有配置 Key：演示降级，route 仍是 SIMPLE")
    void without_key_returns_demo_reply() {
        properties.setApiKey("");

        ChatReply reply = orchestrator.chat(messages(), null, null, null);

        assertTrue(reply.fallback());
        assertTrue(reply.reply().contains("演示模式"));
        assertEquals("SIMPLE", reply.route());
        verify(agentLoopFlow, never()).run(anyList(), anyString());
    }

    @Test
    @DisplayName("Agent 没调工具：route=SIMPLE，steps 只有模型自己的轨迹")
    void no_tool_call_is_simple() {
        when(agentLoopFlow.run(anyList(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new FlowResult("直接回答", List.of("模型给出最终回答"), List.of(), 0));

        ChatReply reply = orchestrator.chat(messages(), null, null, null);

        assertEquals("直接回答", reply.reply());
        assertEquals("SIMPLE", reply.route());
        assertFalse(reply.fallback());
        assertEquals(List.of("模型给出最终回答"), reply.steps());
    }

    @Test
    @DisplayName("Agent 调过工具：route=AGENT，links 与 sources 都带上")
    void tool_calls_make_it_agent() {
        Shop shop = new Shop();
        shop.setId(1L);
        shop.setName("店A");
        when(agentLoopFlow.run(anyList(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new FlowResult("查到店A", List.of("第 1 次工具调用：searchShop → 店A"), List.of(shop), 2));

        ChatReply reply = orchestrator.chat(messages(), null, null, null);

        assertEquals("AGENT", reply.route());
        assertEquals(1, reply.links().size());
        assertEquals(1L, reply.links().get(0).id());
        assertEquals(List.of("店A"), reply.sources());
        assertTrue(reply.steps().get(0).contains("第 1 次工具调用"));
    }

    @Test
    @DisplayName("mode=plan：只留一条弃用提示，仍然走 Agent")
    void plan_mode_is_deprecated_but_does_not_break() {
        when(agentLoopFlow.run(anyList(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new FlowResult("普通回答", List.of("模型给出最终回答"), List.of(), 0));

        ChatReply reply = orchestrator.chat(messages(), null, "plan", null);

        assertEquals(AiChatOrchestrator.DEPRECATED_PLAN_NOTE, reply.steps().get(0));
        assertEquals("SIMPLE", reply.route());
        verify(agentLoopFlow).run(anyList(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("护栏步骤与 metadata 透传，ChatReply 的 7 个字段不变")
    void guard_steps_and_metadata_are_forwarded() {
        when(agentLoopFlow.run(anyList(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new FlowResult("降级摘要", List.of("模型给出最终回答",
                                "护栏拦截：回答未通过事实校验，已降级为数据摘要"),
                        List.of(), 1, new com.xiangli.modules.ai.dto.AiResponseMetadata(120, 20, 140, "STOP")));

        ChatReply reply = orchestrator.chat(messages(), null, null, null);

        assertEquals(7, ChatReply.class.getRecordComponents().length);
        assertTrue(reply.steps().contains("护栏拦截：回答未通过事实校验，已降级为数据摘要"));
        assertEquals(140, reply.metadata().totalTokens());
        assertEquals("AGENT", reply.route());
    }

    @Test
    @DisplayName("能力不匹配：走既有降级文案，steps 记录明确 code，不 500")
    void capability_mismatch_uses_existing_fallback_text() {
        when(agentLoopFlow.run(anyList(), anyString(), anyString(), any(), any(), any()))
                .thenThrow(new AiException("当前模型不支持工具调用（deepseek-reasoner）",
                        AiErrorCodes.CAPABILITY_TOOLS_UNSUPPORTED));

        ChatReply reply = orchestrator.chat(messages(), null, null, null);

        assertTrue(reply.fallback());
        assertEquals("SIMPLE", reply.route());
        assertTrue(reply.steps().stream().anyMatch(step -> step.contains("CAPABILITY_TOOLS_UNSUPPORTED")));
        assertFalse(reply.reply().isBlank());
    }

    @org.junit.jupiter.api.AfterEach
    void stop() {
        compactor.close();
    }

    @Test
    void includesRetrievalAndKeepsLatestCompleteTurn() {
        properties.getMemory().setEnabled(true);
        var cfg = properties.getContext();
        cfg.setMaxPromptTokens(800);
        cfg.setReserveCompletionTokens(100);
        cfg.setRecentTurns(1);
        cfg.setMaxSummaryChars(60);
        var latest = List.of(new ChatMessage("user", "最近"),
                new ChatMessage("assistant", "上一答"), new ChatMessage("user", "你好"));
        var history = new java.util.ArrayList<>(List.of(new ChatMessage("user", "早".repeat(600)),
                new ChatMessage("assistant", "旧回答")));
        history.addAll(latest);
        when(conversation.mergeHistory("id", "你好")).thenReturn(history);
        when(client.chat(anyString(), anyString())).thenReturn("偏好安静");
        when(agentLoopFlow.run(anyList(), anyString(), anyString(), any(), any(), any())).thenAnswer(call -> {
            assertEquals(latest, call.getArgument(0));
            String system = call.getArgument(1);
            assertTrue(system.contains("system"));
            assertTrue(system.contains("【历史摘要】偏好安静"));
            var estimator = new TokenEstimator();
            assertTrue(estimator.estimate(system) + 4 + estimator.estimate(latest) <= cfg.promptBudget());
            return new FlowResult("答", List.of(), List.of(), 0);
        });
        var reply = orchestrator.chat(messages(), null, null, "id");
        assertFalse(reply.fallback());
        assertTrue(reply.steps().contains("摘要：已压缩 2 条"));
        verify(bulkhead).release();
    }

    private static List<ChatMessage> messages() {
        return List.of(new ChatMessage("user", "你好"));
    }
}
