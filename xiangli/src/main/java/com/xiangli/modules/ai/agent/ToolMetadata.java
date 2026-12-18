package com.xiangli.modules.ai.agent;

/**
 * 工具治理元数据。
 * <p>
 * {@code readOnly} 默认 true：本地工具全部只读，MCP 工具也按只读对待；将来加写工具时
 * 必须显式声明 {@code readOnly=false} 并先实现 {@code requiresConfirmation} 的确认流程。
 * 当前只做元数据封装与暴露，**不执行确认逻辑**。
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
