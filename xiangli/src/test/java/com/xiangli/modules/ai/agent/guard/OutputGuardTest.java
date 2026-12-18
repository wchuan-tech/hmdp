package com.xiangli.modules.ai.agent.guard;

import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiException;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.agent.AgentDefinition;
import com.xiangli.modules.ai.dto.AiResponseMetadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 输出护栏单测：结构化校验、超时/异常放行、重写只带系统消息与数据、不调工具。 */
class OutputGuardTest {

    private AiClient aiClient;
    private AiProperties properties;
    private OutputGuard guard;
    private AgentDefinition definition;

    @BeforeEach
    void setUp() {
        aiClient = mock(AiClient.class);
        properties = new AiProperties();
        properties.getGuard().setEnabled(true);
        properties.getGuard().setTimeoutMillis(2000);
        guard = new OutputGuard(aiClient, properties);
        definition = AgentDefinition.from(properties);
    }

    @AfterEach
    void tearDown() {
        guard.shutdown();
    }

    @Test
    @DisplayName("三问都在校验 prompt 里，证据同时包含 observation 与预加载检索上下文")
    void check_prompt_has_three_questions_and_evidence() {
        when(aiClient.chatStructuredWithMeta(anyString(), anyString(), eq(GuardVerdict.class)))
                .thenReturn(new AiClient.CallResult<>(new GuardVerdict(true, List.of(), ""),
                        new AiResponseMetadata(100, 20, 120, "STOP")));

        OutputGuard.GuardOutcome outcome = guard.check(definition, "这家店几点关门",
                "22 点关门", List.of("营业时间 22:00"), "预加载检索结果：评分 4.5", 5000);

        assertTrue(outcome.available());
        assertTrue(outcome.verdict().valid());
        ArgumentCaptor<String> systemCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> userCaptor = ArgumentCaptor.forClass(String.class);
        verify(aiClient).chatStructuredWithMeta(systemCaptor.capture(), userCaptor.capture(), eq(GuardVerdict.class));
        String system = systemCaptor.getValue();
        assertTrue(system.contains("店名"), "应询问店名/评分/人均/地址/营业时间是否有依据");
        assertTrue(system.contains("营业时间"));
        assertTrue(system.contains("数字"));
        assertTrue(system.contains("全名"));
        assertFalse(system.contains("strict"), "不能假设 DeepSeek 支持 strict");
        String user = userCaptor.getValue();
        assertTrue(user.contains("营业时间 22:00"), "tool observation 应是证据");
        assertTrue(user.contains("预加载检索结果：评分 4.5"), "预加载检索上下文也应是证据");
    }

    @Test
    @DisplayName("护栏判 invalid 后，重写请求把 issues 作为系统消息回填且不带工具")
    void rewrite_puts_issues_in_system_message_without_tools() {
        when(aiClient.chatMessagesWithMeta(org.mockito.ArgumentMatchers.anyList()))
                .thenReturn(new AiClient.CallResult<>("修正后的回答",
                        new AiResponseMetadata(80, 10, 90, "STOP")));

        OutputGuard.RewriteOutcome outcome = guard.rewrite(definition, "这家店几点关门",
                "营业到 23 点", List.of("营业时间写错：应为 22 点"),
                List.of("营业时间 22:00"), "预加载数据", 5000);

        assertTrue(outcome.available());
        assertEquals("修正后的回答", outcome.text());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, String>>> messagesCaptor = ArgumentCaptor.forClass(List.class);
        verify(aiClient).chatMessagesWithMeta(messagesCaptor.capture());
        List<Map<String, String>> messages = messagesCaptor.getValue();
        long systemCount = messages.stream().filter(m -> "system".equals(m.get("role"))).count();
        assertEquals(2, systemCount, "规则 + issues 两条系统消息");
        assertTrue(messages.stream().anyMatch(m -> "system".equals(m.get("role"))
                && m.get("content").contains("营业时间写错：应为 22 点")), "issues 必须作为系统消息回填");
        assertTrue(messages.stream().anyMatch(m -> "user".equals(m.get("role"))
                && m.get("content").contains("营业时间 22:00")));
        verify(aiClient, never()).chatWithTools(org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.anyMap());
    }

    @Test
    @DisplayName("护栏校验超时：返回不可用，放行原回答")
    void check_timeout_is_unavailable() {
        properties.getGuard().setTimeoutMillis(50);
        when(aiClient.chatStructuredWithMeta(anyString(), anyString(), eq(GuardVerdict.class)))
                .thenAnswer(invocation -> {
                    Thread.sleep(2000);
                    return new AiClient.CallResult<>(new GuardVerdict(true, List.of(), ""), null);
                });

        OutputGuard.GuardOutcome outcome = guard.check(definition, "问题", "回答",
                List.of("数据"), null, 5000);

        assertFalse(outcome.available());
        assertEquals("timeout", outcome.failure());
    }

    @Test
    @DisplayName("护栏校验异常：返回不可用，不把异常抛给对话")
    void check_exception_is_unavailable() {
        when(aiClient.chatStructuredWithMeta(anyString(), anyString(), eq(GuardVerdict.class)))
                .thenThrow(new AiException("网络错误", "HTTP_ERROR"));

        OutputGuard.GuardOutcome outcome = guard.check(definition, "问题", "回答",
                List.of("数据"), null, 5000);

        assertFalse(outcome.available());
        assertEquals("error", outcome.failure());
    }

    @Test
    @DisplayName("预算耗尽：不发起任何模型调用")
    void no_budget_means_no_model_call() {
        OutputGuard.GuardOutcome outcome = guard.check(definition, "问题", "回答",
                List.of("数据"), null, 0);

        assertFalse(outcome.available());
        verify(aiClient, never()).chatStructuredWithMeta(anyString(), anyString(), eq(GuardVerdict.class));
        verify(aiClient, times(0)).chatMessagesWithMeta(org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    @DisplayName("重写消息只包含显式传入的文本，不携带 reasoning_content 字段")
    void rewrite_messages_never_include_reasoning_content() {
        List<Map<String, String>> messages = OutputGuard.rewriteMessages(definition, "问题", "回答",
                List.of("问题"), List.of("observation"), "context");

        String all = messages.toString();
        assertFalse(all.contains("reasoning_content"));
        assertFalse(all.contains("reasoningContent"));
    }

    @Test
    @DisplayName("重写失败/超时：返回不可用，由上层降级")
    void rewrite_failure_is_unavailable() {
        when(aiClient.chatMessagesWithMeta(org.mockito.ArgumentMatchers.anyList()))
                .thenThrow(new AiException("超时", "HTTP_ERROR"));

        OutputGuard.RewriteOutcome outcome = guard.rewrite(definition, "问题", "原回答",
                List.of("问题"), List.of("数据"), null, 5000);

        assertFalse(outcome.available());
        assertNull(outcome.text());
        assertEquals("error", outcome.failure());
    }
}
