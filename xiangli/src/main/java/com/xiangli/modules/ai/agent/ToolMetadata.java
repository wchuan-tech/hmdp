package com.xiangli.modules.ai.agent;

/**
 * 工具治理元数据。
 * <p>
 * 当前已实现确认拦截：{@code requiresConfirmation=true} 的工具由 {@link GovernedToolCallback} 只创建
 * {@link com.xiangli.modules.ai.agent.action.PendingAction}，必须经登录用户调用确认接口后才由
 * {@code AiToolRegistry.executeConfirmed} 执行。MCP 工具当前仍按只读默认处理（MCP 默认关闭）；
 * 启用 MCP 前需单独评估外部工具的写权限与确认策略。
 *
 * @param name                 工具对外名称（本地名或 MCP 重命名后的名字）
 * @param readOnly             是否只读
 * @param requiresConfirmation 执行前是否需要用户确认（预留，尚未实现执行拦截）
 */
public record ToolMetadata(String name, boolean readOnly, boolean requiresConfirmation) {

    /** 只读工具元数据（本地与当前 MCP 工具的默认值） */
    public static ToolMetadata readOnly(String name) {
        return new ToolMetadata(name, true, false);
    }
}
