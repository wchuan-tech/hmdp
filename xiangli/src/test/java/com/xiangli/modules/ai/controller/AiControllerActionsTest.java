package com.xiangli.modules.ai.controller;

import com.xiangli.common.context.UserHolder;
import com.xiangli.common.result.Result;
import com.xiangli.modules.ai.agent.AiToolRegistry;
import com.xiangli.modules.ai.agent.action.PendingAction;
import com.xiangli.modules.ai.agent.action.PendingActionService;
import com.xiangli.modules.user.dto.UserDTO;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** /ai/actions/* 的失败状态、Redis 兜底与执行幂等（Controller + mock 服务层） */
class AiControllerActionsTest {

    private AiController controller;
    private PendingActionService pending;
    private AiToolRegistry registry;
    private HttpServletResponse response;
    private PendingAction action;

    @BeforeEach
    void setUp() {
        controller = new AiController();
        pending = mock(PendingActionService.class);
        registry = mock(AiToolRegistry.class);
        ReflectionTestUtils.setField(controller, "pendingActionService", pending);
        ReflectionTestUtils.setField(controller, "aiToolRegistry", registry);
        response = mock(HttpServletResponse.class);
        action = new PendingAction("a1", 1L, "conv-1", "favoriteShop", "{\"shopId\":9}",
                System.currentTimeMillis(), System.currentTimeMillis() + 60_000);
        UserDTO user = new UserDTO();
        user.setId(1L);
        UserHolder.saveUser(user);
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
    }

    @Test
    @DisplayName("GET pending：保留原样参数并返回 status=pending")
    void detail_returns_pending_status_and_raw_args() {
        when(pending.view("a1", 1L))
                .thenReturn(new PendingActionService.ActionResult(true, null, action, "pending"));

        Result result = controller.actionDetail("a1", response);

        assertTrue(result.getSuccess());
        Map<?, ?> data = (Map<?, ?>) result.getData();
        assertEquals("pending", data.get("status"));
        assertEquals("favoriteShop", data.get("toolName"));
        assertEquals("{\"shopId\":9}", data.get("args"));
    }

    @Test
    @DisplayName("GET Redis 异常：返回系统繁忙，不抛未捕获异常")
    void detail_redis_failure_returns_system_busy() {
        when(pending.view("a1", 1L)).thenThrow(new RedisConnectionFailureException("down"));

        Result result = controller.actionDetail("a1", response);

        assertFalse(result.getSuccess());
        assertEquals("系统繁忙，请稍后重试", result.getErrorMsg());
    }

    @Test
    @DisplayName("confirm 执行异常：写 failed、审计失败且不自动重试；第二次 confirm 不再执行")
    void confirm_execution_failure_marks_failed_without_retry() {
        when(pending.claim("a1", 1L)).thenReturn(
                new PendingActionService.ActionResult(true, null, action, "processing"),
                new PendingActionService.ActionResult(false, "该操作执行失败，不能重复确认；请重新发起新动作", null, "failed"));
        when(registry.executeConfirmed(eq("favoriteShop"), anyString(), anyMap()))
                .thenThrow(new IllegalStateException("工具炸了"));
        when(pending.markFailed(eq("a1"), eq(action), contains("工具炸了")))
                .thenReturn(new PendingActionService.ActionResult(true, null, action, "failed"));

        Result first = controller.confirmAction("a1", response);
        assertFalse(first.getSuccess());
        assertEquals("操作执行失败，请重新发起新动作", first.getErrorMsg());
        verify(pending).markFailed(eq("a1"), eq(action), contains("工具炸了"));
        verify(pending).audit(eq(1L), eq(action), contains("执行失败"));

        Result second = controller.confirmAction("a1", response);
        assertFalse(second.getSuccess());
        assertTrue(second.getErrorMsg().contains("执行失败"));
        verify(registry, times(1)).executeConfirmed(eq("favoriteShop"), anyString(), anyMap());
    }

    @Test
    @DisplayName("confirm 成功：写 executed 并返回 result/status")
    void confirm_success_marks_executed() {
        when(pending.claim("a1", 1L)).thenReturn(
                new PendingActionService.ActionResult(true, null, action, "processing"));
        when(registry.executeConfirmed(eq("favoriteShop"), anyString(), anyMap())).thenReturn("已收藏");
        when(pending.markExecuted("a1", action))
                .thenReturn(new PendingActionService.ActionResult(true, null, action, "executed"));

        Result result = controller.confirmAction("a1", response);

        assertTrue(result.getSuccess());
        Map<?, ?> data = (Map<?, ?>) result.getData();
        assertEquals("executed", data.get("status"));
        assertEquals("已收藏", data.get("result"));
        verify(pending).markExecuted("a1", action);
        verify(pending).audit(1L, action, "已收藏");
        verify(pending, never()).markFailed(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("confirm：Redis 异常在 claim 阶段兜底为系统繁忙，不执行工具")
    void confirm_redis_failure_returns_system_busy() {
        when(pending.claim("a1", 1L)).thenThrow(new RedisConnectionFailureException("down"));

        Result result = controller.confirmAction("a1", response);

        assertFalse(result.getSuccess());
        assertEquals("系统繁忙，请稍后重试", result.getErrorMsg());
        verify(registry, never()).executeConfirmed(anyString(), anyString(), anyMap());
    }

    @Test
    @DisplayName("confirm：执行成功但状态写回失败时明确告知，不伪装干净成功")
    void confirm_marks_executed_failure_returns_explicit_message() {
        when(pending.claim("a1", 1L)).thenReturn(
                new PendingActionService.ActionResult(true, null, action, "processing"));
        when(registry.executeConfirmed(eq("favoriteShop"), anyString(), anyMap())).thenReturn("已收藏");
        when(pending.markExecuted("a1", action))
                .thenReturn(new PendingActionService.ActionResult(false, "系统繁忙，请稍后重试", action, "unknown"));

        Result result = controller.confirmAction("a1", response);

        assertFalse(result.getSuccess());
        assertEquals("操作已执行，但状态记录失败，请勿重复操作", result.getErrorMsg());
        verify(pending).audit(1L, action, "执行成功但状态记录失败");
        verify(pending, never()).markFailed(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("cancel：成功写 cancelled；Redis 异常返回系统繁忙")
    void cancel_success_and_redis_failure() {
        when(pending.cancel("a1", 1L))
                .thenReturn(new PendingActionService.ActionResult(true, null, action, "cancelled"));
        Result ok = controller.cancelAction("a1", response);
        assertTrue(ok.getSuccess());
        assertEquals("cancelled", ((Map<?, ?>) ok.getData()).get("status"));
        verify(pending).audit(1L, action, "cancelled");

        when(pending.cancel("a2", 1L)).thenThrow(new RedisConnectionFailureException("down"));
        Result fail = controller.cancelAction("a2", response);
        assertFalse(fail.getSuccess());
        assertEquals("系统繁忙，请稍后重试", fail.getErrorMsg());
    }
}
