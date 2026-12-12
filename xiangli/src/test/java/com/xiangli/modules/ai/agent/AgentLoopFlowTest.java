package com.xiangli.modules.ai.agent;

import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.shop.entity.Shop;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link AgentLoopFlow} 的单元测试（原生 function calling 版）。
 * <p>
 * 模型用 mock 的 {@link ChatResponse} 按轮次返回；工具用带 {@code @Tool} 注解的假对象，
 * 走的是和线上同一条 {@link MethodToolCallbackProvider} 装配路径。
 * 这样测的是「循环本身的决策」：什么时候调工具、什么时候收尾、重复与未知工具怎么处理。
 */
class AgentLoopFlowTest {

    private AiClient aiClient;
    private AiProperties properties;
    private FakeTools fakeTools;
    private AgentLoopFlow flow;

    @BeforeEach
    void setUp() {
        aiClient = mock(AiClient.class);
        properties = new AiProperties();
        properties.setAgentMaxSteps(4);
        properties.setAgentTimeoutMillis(25_000);
        fakeTools = new FakeTools();
        List<ToolCallback> callbacks = List.of(MethodToolCallbackProvider.builder()
                .toolObjects(fakeTools)
                .build()
                .getToolCallbacks());
        flow = new AgentLoopFlow(aiClient, properties, callbacks);
    }

    @Test
    @DisplayName("① 不调工具直接回答：1 轮结束、1 条轨迹")
    void answer_without_tools() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenReturn(text("好店A"));

        FlowResult result = flow.run(ask(), "");

        assertEquals("好店A", result.reply());
        assertEquals(1, result.steps().size());
        assertTrue(fakeTools.calls.isEmpty());
        verify(aiClient, times(1)).chatWithTools(anyList(), anyList(), anyMap());
    }

    @Test
    @DisplayName("② 调一次工具再回答：工具 1 次、轨迹 2 条")
    void one_tool_then_answer() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenReturn(
                tools("先查一下火锅店", call("searchShop", "{\"keyword\":\"火锅\"}")),
                text("查到了 2 家"));

        FlowResult result = flow.run(ask(), "");

        assertEquals("查到了 2 家", result.reply());
        assertEquals(List.of("searchShop:火锅"), fakeTools.calls);
        assertEquals(2, result.steps().size());
    }

    @Test
    @DisplayName("③ 一次响应多个工具调用：逐个执行，都记进轨迹")
    void multiple_tool_calls_in_one_response() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenReturn(
                tools("同时查店铺和笔记",
                        call("searchShop", "{\"keyword\":\"火锅\"}"),
                        call("hotBlogs", "{}")),
                text("都查到了"));

        FlowResult result = flow.run(ask(), "");

        assertEquals("都查到了", result.reply());
        assertEquals(List.of("searchShop:火锅", "hotBlogs"), fakeTools.calls);
        // 两条工具轨迹 + 一条最终回答
        assertEquals(3, result.steps().size());
        assertTrue(result.steps().get(1).contains("hotBlogs"));
    }

    @Test
    @DisplayName("④ 未知工具：记轨迹后直接收尾，不重试")
    void unknown_tool_ends_loop() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap()))
                .thenReturn(tools("我想查点东西", call("noSuchTool", "{}")));

        FlowResult result = flow.run(ask(), "");

        assertTrue(result.steps().stream().anyMatch(s -> s.contains("未知工具")));
        assertEquals("我想查点东西", result.reply());
        verify(aiClient, times(1)).chatWithTools(anyList(), anyList(), anyMap());
    }

    @Test
    @DisplayName("⑤ 超过最大步数：工具最多调 maxSteps 次，随后强制汇总")
    void max_steps_then_summary() {
        properties.setAgentMaxSteps(2);
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenReturn(
                tools("第一次", call("searchShop", "{\"keyword\":\"a\"}")),
                tools("第二次", call("searchShop", "{\"keyword\":\"b\"}")),
                tools("第三次", call("searchShop", "{\"keyword\":\"c\"}")));
        when(aiClient.chatMessages(anyList())).thenReturn("汇总：看过两家店");

        FlowResult result = flow.run(ask(), "");

        assertEquals("汇总：看过两家店", result.reply());
        assertEquals(2, fakeTools.calls.size(), "最多只应执行 maxSteps 次");
        verify(aiClient, times(2)).chatWithTools(anyList(), anyList(), anyMap());
        assertTrue(result.steps().stream().anyMatch(s -> s.contains("强制汇总")));
    }

    @Test
    @DisplayName("⑥ 工具抛异常：不中断循环，结果标记为失败")
    void tool_exception_is_captured() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenReturn(
                tools("试试这个", call("boom", "{}")),
                text("那就直接回答"));

        FlowResult result = flow.run(ask(), "");

        assertEquals("那就直接回答", result.reply());
        assertTrue(result.steps().stream().anyMatch(s -> s.contains("执行失败")), "轨迹里应标记工具失败");
    }

    @Test
    @DisplayName("⑦ 相同参数重复调用：第二次跳过，不重复执行")
    void duplicated_call_is_skipped() {
        String same = "{\"keyword\":\"火锅\"}";
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenReturn(
                tools("先查", call("searchShop", same)),
                tools("再查一次", call("searchShop", same)),
                text("够了"));

        FlowResult result = flow.run(ask(), "");

        assertEquals("够了", result.reply());
        assertEquals(1, fakeTools.calls.size(), "重复调用不应再次执行工具");
        assertTrue(result.steps().stream().anyMatch(s -> s.contains("重复调用")));
    }

    @Test
    @DisplayName("⑧ 模型返回空文本且没有工具：用上一轮观察兜底")
    void empty_answer_falls_back_to_observation() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenReturn(
                tools("先查", call("searchShop", "{\"keyword\":\"火锅\"}")),
                text(""));

        FlowResult result = flow.run(ask(), "");

        assertEquals("查到 2 家店", result.reply());
    }

    @Test
    @DisplayName("⑨ 耗时预算极小时快速收尾：不抛异常、回复非空")
    void tiny_timeout_wraps_up_fast() {
        properties.setAgentTimeoutMillis(1);
        when(aiClient.chatMessages(anyList())).thenReturn("兜底回答");

        long start = System.currentTimeMillis();
        FlowResult result = flow.run(ask(), "");
        long elapsed = System.currentTimeMillis() - start;

        assertNotNull(result.reply());
        assertFalse(result.reply().isBlank());
        assertTrue(elapsed < 3_000, "应当快速收尾，实际耗时 " + elapsed + " ms");
    }

    @Test
    @DisplayName("⑩ 工具命中的店铺通过 ToolContext 收集，用于生成链接")
    void shops_are_collected_through_tool_context() {
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenReturn(
                tools("先查", call("searchShop", "{\"keyword\":\"火锅\"}")),
                text("好店A"));

        FlowResult result = flow.run(ask(), "");

        assertEquals(1, result.shops().size());
        assertEquals(1L, result.shops().get(0).getId());
    }

    // ---------------------------------------------------------------- 辅助

    private List<ChatMessage> ask() {
        return List.of(new ChatMessage("user", "推荐几家临桂的火锅店"));
    }

    private static AssistantMessage.ToolCall call(String name, String arguments) {
        return new AssistantMessage.ToolCall("call-" + name, "function", name, arguments);
    }

    private static ChatResponse text(String content) {
        return ChatResponse.builder()
                .generations(List.of(new Generation(AssistantMessage.builder().content(content).build())))
                .build();
    }

    private static ChatResponse tools(String thought, AssistantMessage.ToolCall... calls) {
        AssistantMessage message = AssistantMessage.builder()
                .content(thought)
                .toolCalls(List.of(calls))
                .build();
        return ChatResponse.builder().generations(List.of(new Generation(message))).build();
    }

    /** 假工具：记录调用、往 ToolContext 的收集器里塞一家店 */
    static class FakeTools {

        final List<String> calls = new ArrayList<>();

        @Tool(name = "searchShop", description = "按关键词搜店", resultConverter = PlainTextToolResultConverter.class)
        public String searchShop(@ToolParam(required = false) String keyword, ToolContext ctx) {
            calls.add("searchShop:" + keyword);
            collect(ctx);
            return "查到 2 家店";
        }

        @Tool(name = "hotBlogs", description = "热门笔记", resultConverter = PlainTextToolResultConverter.class)
        public String hotBlogs(ToolContext ctx) {
            calls.add("hotBlogs");
            collect(ctx);
            return "热门笔记 3 条";
        }

        @Tool(name = "boom", description = "总是抛异常")
        public String boom() {
            throw new IllegalStateException("炸了");
        }

        @SuppressWarnings("unchecked")
        private void collect(ToolContext ctx) {
            if (ctx == null || ctx.getContext() == null) {
                return;
            }
            Object box = ctx.getContext().get(AiToolBox.SHOPS_KEY);
            if (box instanceof List<?>) {
                Shop shop = new Shop();
                shop.setId(1L);
                shop.setName("测试店");
                ((List<Shop>) box).add(shop);
            }
        }
    }
}
