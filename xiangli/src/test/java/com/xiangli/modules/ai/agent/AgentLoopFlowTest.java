package com.xiangli.modules.ai.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.ChatMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link AgentLoopFlow} 的单元测试。
 * <p>
 * 模型与工具都用 mock：模型按轮次返回预设字符串，工具返回预设观察结果。
 * 这样测的是「循环本身的决策」——什么时候收尾、什么时候纠正、什么时候兜底，
 * 而不是模型说了什么。
 */
class AgentLoopFlowTest {

    private AiClient aiClient;
    private AiToolBox toolBox;
    private AiProperties properties;
    private AgentLoopFlow flow;

    @BeforeEach
    void setUp() {
        aiClient = mock(AiClient.class);
        toolBox = mock(AiToolBox.class);
        properties = new AiProperties();
        properties.setAgentMaxSteps(4);
        properties.setAgentMaxRetries(1);
        properties.setAgentTimeoutMillis(25_000);
        when(toolBox.describe()).thenReturn("- searchShop {...}");
        flow = new AgentLoopFlow(aiClient, toolBox, properties, new AgentJson(new ObjectMapper()));
    }

    @Test
    @DisplayName("① 直接给 final：1 轮结束、不调工具、只记 1 条轨迹")
    void final_on_first_round() {
        when(aiClient.chatMessages(anyList())).thenReturn("{\"thought\":\"够答了\",\"final\":\"好店A\"}");

        FlowResult result = flow.run(ask(), "");

        assertEquals("好店A", result.reply());
        assertEquals(1, result.steps().size());
        verify(toolBox, never()).call(any(), any());
        verify(aiClient, times(1)).chatMessages(anyList());
    }

    @Test
    @DisplayName("② 先调工具再给 final：工具 1 次、轨迹 2 条")
    void tool_then_final() {
        when(aiClient.chatMessages(anyList())).thenReturn(
                "{\"thought\":\"先查火锅\",\"action\":\"searchShop\",\"args\":{\"keyword\":\"火锅\"}}",
                "{\"thought\":\"够了\",\"final\":\"查到了 2 家\"}");
        when(toolBox.call(eq("searchShop"), any())).thenReturn(new AiToolBox.ToolResult("查到 2 家店", List.of()));

        FlowResult result = flow.run(ask(), "");

        assertEquals("查到了 2 家", result.reply());
        assertEquals(2, result.steps().size());
        verify(toolBox, times(1)).call(eq("searchShop"), any());
    }

    @Test
    @DisplayName("③ 第一轮纯文本不当回答，纠正后取第二轮的 final")
    void plain_text_is_corrected() {
        when(aiClient.chatMessages(anyList())).thenReturn(
                "好的，我来查一下",
                "{\"thought\":\"直接答\",\"final\":\"好店B\"}");

        FlowResult result = flow.run(ask(), "");

        assertEquals("好店B", result.reply());
        verify(aiClient, times(2)).chatMessages(anyList());
        verify(toolBox, never()).call(any(), any());
    }

    @Test
    @DisplayName("④ 连续两轮纯文本：纠正额度用尽后按原文兜底，不抛异常")
    void correction_exhausted_falls_back_to_raw() {
        when(aiClient.chatMessages(anyList())).thenReturn("第一段纯文本", "第二段纯文本");

        FlowResult result = flow.run(ask(), "");

        assertEquals("第二段纯文本", result.reply());
        assertTrue(result.steps().stream().anyMatch(s -> s.contains("格式纠正失败")),
                "轨迹里应记录纠正失败");
        verify(aiClient, times(2)).chatMessages(anyList());
    }

    @Test
    @DisplayName("⑤ final 为空串不算回答，触发纠正")
    void empty_final_is_corrected() {
        when(aiClient.chatMessages(anyList())).thenReturn(
                "{\"thought\":\"想直接答\",\"final\":\"\"}",
                "{\"final\":\"补上的回答\"}");

        FlowResult result = flow.run(ask(), "");

        assertEquals("补上的回答", result.reply());
        assertTrue(result.steps().stream().anyMatch(s -> s.contains("final 内容为空")));
    }

    @Test
    @DisplayName("⑥ 未知工具：回填观察继续循环，不占纠正额度")
    void unknown_tool_continues_loop() {
        when(aiClient.chatMessages(anyList())).thenReturn(
                "{\"action\":\"noSuchTool\",\"args\":{}}",
                "{\"final\":\"换个说法\"}");
        when(toolBox.call(eq("noSuchTool"), any()))
                .thenReturn(new AiToolBox.ToolResult("未知工具：noSuchTool，可用工具见说明。", List.of()));

        FlowResult result = flow.run(ask(), "");

        assertEquals("换个说法", result.reply());
        assertTrue(result.steps().stream().anyMatch(s -> s.contains("工具调用未生效")));
        verify(toolBox, times(1)).call(eq("noSuchTool"), any());
    }

    @Test
    @DisplayName("⑦ 相同参数重复调用：不重复执行工具，回填重复提示")
    void repeated_call_is_blocked() {
        String same = "{\"action\":\"searchShop\",\"args\":{\"keyword\":\"火锅\"}}";
        when(aiClient.chatMessages(anyList())).thenReturn(same, same, "{\"final\":\"重复后收尾\"}");
        when(toolBox.call(eq("searchShop"), any())).thenReturn(new AiToolBox.ToolResult("查到 2 家", List.of()));

        FlowResult result = flow.run(ask(), "");

        assertEquals("重复后收尾", result.reply());
        verify(toolBox, times(1)).call(eq("searchShop"), any());
        assertTrue(result.steps().stream().anyMatch(s -> s.contains("重复调用")));
    }

    @Test
    @DisplayName("⑧ 每轮都调工具：最多 4 次，随后强制汇总且回复非空")
    void max_steps_then_summary() {
        when(aiClient.chatMessages(anyList())).thenReturn(
                "{\"action\":\"searchShop\",\"args\":{\"keyword\":\"k1\"}}",
                "{\"action\":\"searchShop\",\"args\":{\"keyword\":\"k2\"}}",
                "{\"action\":\"searchShop\",\"args\":{\"keyword\":\"k3\"}}",
                "{\"action\":\"searchShop\",\"args\":{\"keyword\":\"k4\"}}",
                "汇总：四家店都看过");
        when(toolBox.call(eq("searchShop"), any())).thenReturn(new AiToolBox.ToolResult("查到 1 家", List.of()));

        FlowResult result = flow.run(ask(), "");

        assertNotNull(result.reply());
        assertFalse(result.reply().isBlank());
        assertEquals("汇总：四家店都看过", result.reply());
        verify(toolBox, times(4)).call(eq("searchShop"), any());
        verify(aiClient, times(5)).chatMessages(anyList());
        assertTrue(result.steps().stream().anyMatch(s -> s.contains("强制汇总")));
    }

    @Test
    @DisplayName("⑨ 缺 thought 的旧格式仍然可用")
    void old_format_without_thought() {
        when(aiClient.chatMessages(anyList())).thenReturn(
                "{\"action\":\"searchShop\",\"args\":{\"keyword\":\"火锅\"}}",
                "{\"final\":\"旧格式也能用\"}");
        when(toolBox.call(eq("searchShop"), any())).thenReturn(new AiToolBox.ToolResult("查到 2 家", List.of()));

        FlowResult result = assertDoesNotThrow(() -> flow.run(ask(), ""));

        assertEquals("旧格式也能用", result.reply());
        verify(toolBox, times(1)).call(eq("searchShop"), any());
    }

    @Test
    @DisplayName("⑩ 耗时预算极小时快速收尾：不超时、不抛异常、回复非空")
    void tiny_timeout_wraps_up_fast() {
        properties.setAgentTimeoutMillis(1);
        when(aiClient.chatMessages(anyList())).thenReturn("兜底回答");

        long start = System.currentTimeMillis();
        FlowResult result = assertDoesNotThrow(() -> flow.run(ask(), ""));
        long elapsed = System.currentTimeMillis() - start;

        assertNotNull(result.reply());
        assertFalse(result.reply().isBlank());
        assertTrue(elapsed < 3_000, "应当快速收尾，实际耗时 " + elapsed + " ms");
    }

    private List<ChatMessage> ask() {
        return List.of(new ChatMessage("user", "推荐几家临桂的火锅店"));
    }
}
