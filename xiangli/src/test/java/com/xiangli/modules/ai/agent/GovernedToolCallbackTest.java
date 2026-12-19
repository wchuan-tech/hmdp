package com.xiangli.modules.ai.agent;

import com.xiangli.modules.ai.agent.action.AiActionToolBox;
import com.xiangli.modules.ai.agent.action.PendingAction;
import com.xiangli.modules.ai.agent.action.PendingActionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 人工确认拦截单测：requiresConfirmation 工具在非确认路径绝不执行 delegate。 */
class GovernedToolCallbackTest {

    @Test
    void requires_confirmation_tool_creates_pending_action_without_executing_delegate() {
        ToolCallback delegate = mock(ToolCallback.class);
        PendingActionService pending = mock(PendingActionService.class);
        PendingAction action = new PendingAction("act-1", 1L, "conv-1", "favoriteShop",
                "{\"shopId\":9}", 1L, 2L);
        when(pending.create(1L, "conv-1", "favoriteShop", "{\"shopId\":9}")).thenReturn(action);
        GovernedToolCallback callback = new GovernedToolCallback(delegate,
                new ToolMetadata("favoriteShop", false, true), pending);
        AgentTrace trace = new AgentTrace(4, System.currentTimeMillis() + 60_000);
        Map<String, Object> context = new HashMap<>();
        context.put(AiActionToolBox.USER_ID_KEY, 1L);
        context.put(AiActionToolBox.CONVERSATION_ID_KEY, "conv-1");
        context.put(AgentTrace.KEY, trace);

        String result = callback.call("{\"shopId\":9}", new ToolContext(context));

        verify(delegate, never()).call(anyString());
        verify(delegate, never()).call(anyString(), org.mockito.ArgumentMatchers.any(ToolContext.class));
        assertTrue(result.contains("需要用户确认"));
        assertTrue(result.contains("favoriteShop"));
        assertTrue(result.contains("{\"shopId\":9}"));
        assertTrue(result.contains("act-1"));
        assertTrue(trace.steps().stream().anyMatch(step -> step.contains("待确认操作") && step.contains("favoriteShop")));
    }

    @Test
    @DisplayName("确认服务不可用：返回安全文案，不执行 delegate，不抛异常")
    void pending_store_unavailable_returns_safe_message() {
        ToolCallback delegate = mock(ToolCallback.class);
        PendingActionService pending = mock(PendingActionService.class);
        when(pending.create(anyLong(), any(), anyString(), anyString()))
                .thenThrow(new PendingActionService.PendingActionUnavailableException());
        GovernedToolCallback callback = new GovernedToolCallback(delegate,
                new ToolMetadata("favoriteShop", false, true), pending);
        Map<String, Object> context = new HashMap<>();
        context.put(AiActionToolBox.USER_ID_KEY, 1L);
        context.put(AiActionToolBox.CONVERSATION_ID_KEY, "conv-1");

        String result = callback.call("{\"shopId\":9}", new ToolContext(context));

        assertTrue(result.contains("确认服务暂不可用"));
        verify(delegate, never()).call(anyString());
        verify(delegate, never()).call(anyString(), any(ToolContext.class));
        verify(pending).create(anyLong(), any(), anyString(), anyString());
    }

    @Test
    void anonymous_user_cannot_create_pending_action() {
        ToolCallback delegate = mock(ToolCallback.class);
        PendingActionService pending = mock(PendingActionService.class);
        GovernedToolCallback callback = new GovernedToolCallback(delegate,
                new ToolMetadata("favoriteShop", false, true), pending);

        String result = callback.call("{\"shopId\":9}", new ToolContext(Map.of()));

        verify(pending, never()).create(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), anyString(), anyString());
        verify(delegate, never()).call(anyString());
        verify(delegate, never()).call(anyString(), org.mockito.ArgumentMatchers.any(ToolContext.class));
        assertTrue(result.contains("请先登录") || result.contains("登录"));
    }

    @Test
    void call_without_tool_context_does_not_bypass_confirmation() {
        ToolCallback delegate = mock(ToolCallback.class);
        GovernedToolCallback callback = new GovernedToolCallback(delegate,
                new ToolMetadata("favoriteShop", false, true), mock(PendingActionService.class));

        String result = callback.call("{\"shopId\":9}");

        verify(delegate, never()).call(anyString());
        assertTrue(result.contains("需要登录"));
    }

    @Test
    void normal_tool_delegates_unchanged() {
        ToolCallback delegate = mock(ToolCallback.class);
        when(delegate.call("{}", null)).thenReturn("ok");
        when(delegate.call("{}")).thenReturn("ok");
        GovernedToolCallback callback = new GovernedToolCallback(delegate,
                ToolMetadata.readOnly("searchShop"), mock(PendingActionService.class));

        assertTrue("ok".equals(callback.call("{}")) || "ok".equals(callback.call("{}", new ToolContext(Map.of()))));
        verify(delegate).call("{}");
    }
}
