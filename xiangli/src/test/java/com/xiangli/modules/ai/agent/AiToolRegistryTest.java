package com.xiangli.modules.ai.agent;

import com.xiangli.modules.ai.mcp.McpToolCallbackAdapter;
import com.xiangli.modules.ai.mcp.McpToolProvider;
import com.xiangli.modules.content.service.IBlogService;
import com.xiangli.modules.shop.service.IShopService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 工具注册表的测试：本地与 MCP 工具的合并、重名加前缀、总量截断、未启用时不变。
 */
class AiToolRegistryTest {

    private AiToolBox toolBox;
    private McpToolProvider mcpToolProvider;
    private AiToolRegistry registry;

    @BeforeEach
    void setUp() {
        toolBox = new AiToolBox(mock(IShopService.class), mock(IBlogService.class));
        mcpToolProvider = mock(McpToolProvider.class);
        registry = new AiToolRegistry(toolBox, mcpToolProvider);
    }

    @Test
    @DisplayName("MCP 未启用：工具列表就是本地三个")
    void mcp_disabled_keeps_local_tools() {
        when(mcpToolProvider.toolCallbacks()).thenReturn(List.of());

        List<String> names = names();

        assertEquals(3, names.size());
        assertTrue(names.containsAll(List.of("searchShop", "shopDetail", "hotBlogs")));
    }

    @Test
    @DisplayName("MCP 工具不重名：原样追加，本地在前")
    void mcp_tools_appended_after_local() {
        when(mcpToolProvider.toolCallbacks()).thenReturn(List.of(fake("shopPitch")));

        List<String> names = names();

        assertEquals(4, names.size());
        assertEquals("shopPitch", names.get(3), "MCP 工具应排在本地工具之后");
    }

    @Test
    @DisplayName("MCP 工具与本地重名：加 mcp_ 前缀，不覆盖本地")
    void conflicting_mcp_tool_is_prefixed() {
        when(mcpToolProvider.toolCallbacks()).thenReturn(List.of(fake("searchShop")));

        List<String> names = names();

        assertTrue(names.contains("searchShop"));
        assertTrue(names.contains("mcp_searchShop"));
        assertEquals(4, names.size());
    }

    @Test
    @DisplayName("工具总数超过上限：截断到 20 个")
    void exceeds_max_tools_is_truncated() {
        List<ToolCallback> many = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            many.add(fake("mcpTool" + i));
        }
        when(mcpToolProvider.toolCallbacks()).thenReturn(many);

        assertEquals(20, registry.toolCallbacks().size());
    }

    @Test
    @DisplayName("MCP 工具执行抛异常：转成错误文本，不外抛")
    void mcp_tool_exception_is_converted_to_text() {
        ToolCallback broken = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name("broken").description("坏工具").inputSchema("{}").build();
            }

            @Override
            public String call(String arguments) {
                throw new IllegalStateException("外部进程挂了");
            }
        };
        McpToolCallbackAdapter adapter = new McpToolCallbackAdapter(broken, "broken");

        String result = adapter.call("{}");

        assertTrue(result.startsWith("工具 broken 执行失败"));
    }

    private List<String> names() {
        return registry.toolCallbacks().stream()
                .map(callback -> callback.getToolDefinition().name())
                .toList();
    }

    private static ToolCallback fake(String name) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(name).description(name).inputSchema("{}").build();
            }

            @Override
            public String call(String arguments) {
                return name + " 的观察结果";
            }
        };
    }
}
