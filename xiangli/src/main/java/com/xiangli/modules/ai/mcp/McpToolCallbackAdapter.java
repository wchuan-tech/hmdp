package com.xiangli.modules.ai.mcp;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * MCP 工具的适配层。
 * <p>
 * 做两件事：
 * <ul>
 *   <li><b>改名</b>：和本地工具重名时加 {@code mcp_} 前缀，避免静默覆盖；</li>
 *   <li><b>兜底</b>：外部进程随时可能挂掉，调用异常转成一段错误文本返回给模型，
 *       不让异常冲出 Agent 循环。</li>
 * </ul>
 */
public class McpToolCallbackAdapter implements ToolCallback {

    private final ToolCallback delegate;
    private final String name;
    private final ToolDefinition definition;

    public McpToolCallbackAdapter(ToolCallback delegate, String name) {
        this.delegate = delegate;
        this.name = name;
        ToolDefinition origin = delegate.getToolDefinition();
        this.definition = ToolDefinition.builder()
                .name(name)
                .description(origin.description())
                .inputSchema(origin.inputSchema())
                .build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public String call(String arguments) {
        return call(arguments, null);
    }

    @Override
    public String call(String arguments, ToolContext toolContext) {
        try {
            String result = toolContext == null
                    ? delegate.call(arguments)
                    : delegate.call(arguments, toolContext);
            return result == null ? "" : result;
        } catch (Exception e) {
            return "工具 " + name + " 执行失败：" + e.getMessage();
        }
    }
}
