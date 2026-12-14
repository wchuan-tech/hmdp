package com.xiangli.modules.ai.agent;

import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiException;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.shop.entity.Shop;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link AgentLoopFlow} 的编排测试（框架驱动版）。
 * <p>
 * 工具循环在真实环境里发生在 {@code ChatModel} 内部，这里用 mock 的 {@link AiClient}
 * 模拟「工具已经执行过」的效果：往请求级 {@link AgentTrace} 里写轨迹、往 shops 收集器里塞店铺，
 * 再返回最终文本。轨迹与上限的细节逻辑在 {@link TracedToolCallingManagerTest} 里单独测。
 */
class AgentLoopFlowTest {

    private AiClient aiClient;
    private AiProperties properties;
    private AgentLoopFlow flow;

    @BeforeEach
    void setUp() {
        aiClient = mock(AiClient.class);
        properties = new AiProperties();
        properties.setAgentMaxSteps(4);
        properties.setAgentTimeoutMillis(25_000);
        flow = new AgentLoopFlow(aiClient, properties, List.<ToolCallback>of());
    }

    @Test
    @DisplayName("① 模型直接返回文本：不调工具，1 条轨迹")
    void direct_answer() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenReturn(text("好店A"));

        FlowResult result = flow.run(ask(), "");

        assertEquals("好店A", result.reply());
        assertEquals(0, result.toolCalls(), "没有调工具时计数为 0");
        assertEquals(1, result.steps().size());
        assertEquals("模型给出最终回答", result.steps().get(0));
        assertTrue(result.shops().isEmpty());
    }

    @Test
    @DisplayName("② 工具执行过一次：轨迹 2 条，店铺被收集")
    void tool_then_answer() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenAnswer(invocation -> {
            Map<String, Object> context = invocation.getArgument(2);
            AgentTrace trace = (AgentTrace) context.get(AgentTrace.KEY);
            trace.record("searchShop", "{\"keyword\":\"火锅\"}", "查到 2 家店");
            shops(context).add(shop(1L));
            return text("查到了两家火锅店");
        });

        FlowResult result = flow.run(ask(), "");

        assertEquals("查到了两家火锅店", result.reply());
        assertEquals(1, result.toolCalls(), "调过一次工具");
        assertEquals(2, result.steps().size());
        assertTrue(result.steps().get(0).contains("searchShop"));
        assertEquals(1, result.shops().size());
    }

    @Test
    @DisplayName("③ 模型答空：回落到最后一轮工具结果首行")
    void empty_answer_falls_back_to_observation() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenAnswer(invocation -> {
            AgentTrace trace = (AgentTrace) ((Map<String, Object>) invocation.getArgument(2)).get(AgentTrace.KEY);
            trace.record("hotBlogs", "{}", "热门笔记：\n- 《海草房》23 赞\n- 《查尔曼》23 赞");
            return text("");
        });

        FlowResult result = flow.run(ask(), "");

        assertEquals("热门笔记：", result.reply());
    }

    @Test
    @DisplayName("④ 模型答空且没有工具结果：固定兜底文案")
    void empty_answer_without_observation_uses_fallback() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenReturn(text(""));

        FlowResult result = flow.run(ask(), "");

        assertTrue(result.reply().contains("暂时没能答上来"));
        assertFalse(result.reply().isBlank());
    }

    @Test
    @DisplayName("⑤ 模型调用失败：异常向上抛，由上层降级")
    void ai_failure_propagates() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap()))
                .thenThrow(new AiException("调用 AI 失败", "HTTP_ERROR"));

        assertThrows(AiException.class, () -> flow.run(ask(), ""));
    }

    @Test
    @DisplayName("⑥ 并发两次请求：轨迹与店铺互不串")
    void concurrent_requests_are_isolated() throws Exception {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenAnswer(invocation -> {
            Map<String, Object> toolContext = invocation.getArgument(2);
            List<Map<String, String>> payload = invocation.getArgument(0);
            String marker = payload.stream()
                    .map(message -> message.get("content"))
                    .filter(content -> content != null && content.contains("marker="))
                    .findFirst()
                    .map(content -> content.substring(content.indexOf("marker=") + 7).trim())
                    .orElse("?");
            AgentTrace trace = (AgentTrace) toolContext.get(AgentTrace.KEY);
            trace.record("searchShop", "{\"keyword\":\"" + marker + "\"}", "查到 1 家店");
            shops(toolContext).add(shop(marker.equals("a") ? 1L : 2L));
            return text("答复-" + marker);
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<FlowResult> first = () -> flow.run(ask(), "marker=a");
            Callable<FlowResult> second = () -> flow.run(ask(), "marker=b");
            Future<FlowResult> f1 = pool.submit(first);
            Future<FlowResult> f2 = pool.submit(second);

            FlowResult r1 = f1.get();
            FlowResult r2 = f2.get();

            assertTrue(r1.steps().get(0).contains("a"));
            assertTrue(r2.steps().get(0).contains("b"));
            assertEquals(1L, r1.shops().get(0).getId());
            assertEquals(2L, r2.shops().get(0).getId());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("⑦ 工具次数超限：不抛错，已查到的结果仍返回给用户")
    void tool_limit_reuses_collected_data() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenAnswer(invocation -> {
            Map<String, Object> context = invocation.getArgument(2);
            AgentTrace trace = (AgentTrace) context.get(AgentTrace.KEY);
            trace.record("hotBlogs", "{}", "查到大唐不夜城等 5 家店");
            shops(context).add(shop(7L));
            throw new AiException("工具调用次数超过上限", "TOOL_LIMIT");
        });

        FlowResult result = flow.run(ask(), "");

        assertTrue(result.reply().contains("工具调用次数到上限"), "应说明预算耗尽的原因");
        assertTrue(result.reply().contains("大唐不夜城"), "已查到的数据必须保留");
        assertEquals(1, result.shops().size(), "店铺链接不能丢");
        assertEquals(7L, result.shops().get(0).getId());
        assertTrue(result.steps().contains("工具预算耗尽，用已查到的数据兜底"));
    }

    @Test
    @DisplayName("⑧ 工具超时：同样用已查数据兜底，而不是整段丢弃")
    void tool_timeout_reuses_collected_data() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenAnswer(invocation -> {
            Map<String, Object> context = invocation.getArgument(2);
            AgentTrace trace = (AgentTrace) context.get(AgentTrace.KEY);
            trace.record("shopDetail", "{\"shopId\":1}", "店1：评分 4.5，人均 60 元");
            throw new AiException("工具调用超出耗时预算", "TOOL_TIMEOUT");
        });

        FlowResult result = flow.run(ask(), "");

        assertTrue(result.reply().contains("查询耗时超出预算"));
        assertTrue(result.reply().contains("店1"));
    }

    @Test
    @DisplayName("⑨ 一次对话里调了两次工具：toolCalls 精确为 2")
    void counts_multiple_tool_calls() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenAnswer(invocation -> {
            Map<String, Object> context = invocation.getArgument(2);
            AgentTrace trace = (AgentTrace) context.get(AgentTrace.KEY);
            trace.record("shopDetail", "{\"shopId\":1}", "店1：4.5 分");
            trace.record("hotBlogs", "{}", "热门笔记 5 篇");
            return text("两家店都看过了");
        });

        FlowResult result = flow.run(ask(), "");

        assertEquals(2, result.toolCalls(), "两次工具调用都要计数");
        assertEquals(3, result.steps().size(), "两次工具 + 最终回答");
    }
    // ---------------------------------------------------------------- 辅助

    private List<ChatMessage> ask() {
        return List.of(new ChatMessage("user", "推荐几家临桂的火锅店"));
    }

    @SuppressWarnings("unchecked")
    private static List<Shop> shops(Map<String, Object> context) {
        return (List<Shop>) context.get(AiToolBox.SHOPS_KEY);
    }

    private static ChatResponse text(String content) {
        return ChatResponse.builder()
                .generations(List.of(new Generation(AssistantMessage.builder().content(content).build())))
                .build();
    }

    private static Shop shop(Long id) {
        Shop shop = new Shop();
        shop.setId(id);
        shop.setName("店" + id);
        return shop;
    }
}
