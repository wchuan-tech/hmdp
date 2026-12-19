package com.xiangli.modules.ai.agent;

import com.xiangli.modules.ai.agent.action.AiActionToolBox;
import com.xiangli.modules.ai.agent.action.PendingAction;
import com.xiangli.modules.ai.agent.action.PendingActionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.Map;

/**
 * 给工具回调挂上治理元数据（readOnly / requiresConfirmation），并执行人工确认拦截。
 * <p>
 * 安全边界：{@code requiresConfirmation=true} 的工具在这里**只创建待确认动作**，绝不执行 delegate；
 * 只有 Controller 的 confirm 接口经 PendingActionService 原子领取后，才通过注册表的
 * {@code executeConfirmed} 直接调用原始回调。agent 没有确认工具，无法自动确认。
 */
@Slf4j
public final class GovernedToolCallback implements ToolCallback {

    private final ToolCallback delegate;
    private final ToolMetadata metadata;
    private final PendingActionService pendingActions;

    public GovernedToolCallback(ToolCallback delegate, ToolMetadata metadata, PendingActionService pendingActions) {
        this.delegate = delegate;
        this.metadata = metadata;
        this.pendingActions = pendingActions;
    }

    public ToolMetadata metadata() {
        return metadata;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public org.springframework.ai.tool.metadata.ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String arguments) {
        if (!metadata.requiresConfirmation()) {
            return delegate.call(arguments);
        }
        return call(arguments, null);
    }

    @Override
    public String call(String arguments, ToolContext toolContext) {
        if (!metadata.requiresConfirmation()) {
            return delegate.call(arguments, toolContext);
        }
        String rawArgs = arguments == null || arguments.isBlank() ? "{}" : arguments;
        Map<String, Object> context = toolContext == null ? null : toolContext.getContext();
        Long userId = context == null ? null : asLong(context.get(AiActionToolBox.USER_ID_KEY));
        if (userId == null) {
            return "该操作需要登录后才能进行，未创建待确认动作。";
        }
        if (pendingActions == null) {
            return "该操作需要用户确认，但确认服务暂不可用，未执行。";
        }
        String conversationId = context == null ? null : asString(context.get(AiActionToolBox.CONVERSATION_ID_KEY));
        PendingAction action;
        try {
            action = pendingActions.create(userId, conversationId, metadata.name(), rawArgs);
        } catch (Exception e) {
            log.warn("创建待确认动作失败：tool={}, error={}", metadata.name(), e.getClass().getSimpleName());
            return "该操作需要用户确认，但确认服务暂不可用，未执行。";
        }
        // steps 中展示原始工具名与参数（不截断），供用户/前端核对后再确认
        if (context != null && context.get(AgentTrace.KEY) instanceof AgentTrace trace) {
            trace.addNote("待确认操作：" + metadata.name() + " 参数 " + rawArgs
                    + "（动作ID：" + action.id() + "，有效期内确认）");
        }
        return "该操作需要用户确认：工具 " + metadata.name() + "，参数 " + rawArgs
                + "；动作 ID：" + action.id() + "，请在有效期内确认后才会执行。未经确认不会执行。";
    }

    private static Long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return null;
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
