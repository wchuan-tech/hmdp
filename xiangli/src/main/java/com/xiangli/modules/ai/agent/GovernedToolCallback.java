package com.xiangli.modules.ai.agent;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * 给工具回调挂上治理元数据（readOnly / requiresConfirmation），其余行为全部透传。
 * 目前只封装不拦截；将来实现写工具确认时，在管理器执行工具前读取这里的 metadata 即可。
 */
public final class GovernedToolCallback implements ToolCallback {

    private final ToolCallback delegate;
    private final ToolMetadata metadata;

    public GovernedToolCallback(ToolCallback delegate, ToolMetadata metadata) {
        this.delegate = delegate;
        this.metadata = metadata;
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
        return delegate.call(arguments);
    }

    @Override
    public String call(String arguments, ToolContext toolContext) {
        return delegate.call(arguments, toolContext);
    }
}
