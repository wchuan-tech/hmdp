package com.xiangli.modules.ai.agent;

import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.agent.action.AiActionToolBox;
import com.xiangli.modules.ai.agent.action.PendingAction;
import com.xiangli.modules.ai.agent.action.PendingActionService;
import com.xiangli.modules.ai.mcp.McpClientProperties;
import com.xiangli.modules.ai.mcp.McpToolCallbackAdapter;
import com.xiangli.modules.ai.mcp.McpToolProvider;
import com.xiangli.modules.content.service.IBlogService;
import com.xiangli.modules.shop.service.IShopService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 工具注册表的测试：本地与 MCP 工具的合并、重名加前缀、总量截断、未启用时不变。
 */
class AiToolRegistryTest {

    private AiToolBox toolBox;
    private McpToolProvider mcpToolProvider;
    private McpClientProperties mcpProperties;
    private AiActionToolBox actionToolBox;
    private PendingActionService pendingActionService;
    private AiProperties aiProperties;
    private AiToolRegistry registry;

    @BeforeEach
    void setUp() {
        toolBox = new AiToolBox(mock(IShopService.class), mock(IBlogService.class));
        mcpToolProvider = mock(McpToolProvider.class);
        mcpProperties = new McpClientProperties();
        actionToolBox = new AiActionToolBox(mock(IShopService.class), mock(StringRedisTemplate.class));
        pendingActionService = mock(PendingActionService.class);
        aiProperties = new AiProperties();
        registry = new AiToolRegistry(toolBox, mcpToolProvider, mcpProperties,
                actionToolBox, pendingActionService, aiProperties);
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

    @Test
    @DisplayName("MCP include 名单：只暴露名单内工具；留空保持全部")
    void mcp_include_filters_tools() {
        when(mcpToolProvider.toolCallbacks()).thenReturn(List.of(fake("shopPitch"), fake("hotBlogs")));
        mcpProperties.setIncludeTools(List.of("shopPitch"));

        List<String> names = names();

        assertEquals(4, names.size(), "3 个本地工具 + 1 个名单内 MCP 工具");
        assertTrue(names.contains("shopPitch"));
        assertEquals(1, names.stream().filter("hotBlogs"::equals).count(), "只保留本地 hotBlogs");
        assertTrue(names.stream().noneMatch(name -> name.startsWith("mcp_hotBlogs")), "MCP 同名工具应被名单过滤");
    }

    @Test
    @DisplayName("MCP exclude 优先级高于 include")
    void mcp_exclude_wins_over_include() {
        when(mcpToolProvider.toolCallbacks()).thenReturn(List.of(fake("shopPitch"), fake("weather")));
        mcpProperties.setIncludeTools(List.of("shopPitch", "weather"));
        mcpProperties.setExcludeTools(List.of("weather"));

        List<String> names = names();

        assertEquals(4, names.size());
        assertTrue(names.contains("shopPitch"));
        assertTrue(names.stream().noneMatch("weather"::equals));
    }

    @Test
    @DisplayName("本地工具默认元数据：只读、无需确认（MCP 不再默认只读）")
    void local_tools_are_read_only_without_confirmation() {
        when(mcpToolProvider.toolCallbacks()).thenReturn(List.of(fake("shopPitch"), fake("weather")));

        List<ToolCallback> callbacks = registry.toolCallbacks();
        for (ToolCallback callback : callbacks) {
            if (!List.of("searchShop", "shopDetail", "hotBlogs").contains(callback.getToolDefinition().name())) {
                continue;
            }
            assertTrue(callback instanceof GovernedToolCallback);
            ToolMetadata metadata = ((GovernedToolCallback) callback).metadata();
            assertTrue(metadata.readOnly(), "本地工具应按只读处理");
            assertFalse(metadata.requiresConfirmation(), "本地只读工具不需要确认");
            assertEquals(callback.getToolDefinition().name(), metadata.name());
        }
    }

    @Test
    @DisplayName("MCP 默认 fail-closed：requiresConfirmation=true，调用只创建 pending 不执行")
    void mcp_defaults_to_confirmation_and_never_executes_delegate() {
        when(mcpToolProvider.toolCallbacks()).thenReturn(List.of(fake("shopPitch")));
        when(pendingActionService.create(anyLong(), any(), eq("shopPitch"), anyString()))
                .thenReturn(new PendingAction("mcp-act-1", 1L, "conv-1", "shopPitch", "{}", 1L, 2L));

        ToolCallback callback = callback("shopPitch");
        ToolMetadata metadata = ((GovernedToolCallback) callback).metadata();
        assertFalse(metadata.readOnly(), "MCP 工具默认必须按非只读处理");
        assertTrue(metadata.requiresConfirmation(), "MCP 工具默认必须需要人工确认");

        String result = callback.call("{\"x\":1}", new ToolContext(Map.of(
                AiActionToolBox.USER_ID_KEY, 1L, AiActionToolBox.CONVERSATION_ID_KEY, "conv-1")));

        assertTrue(result.contains("需要用户确认"));
        assertTrue(result.contains("mcp-act-1"));
        assertFalse(result.contains("shopPitch 的观察结果"), "未确认的 MCP 工具绝不能执行 delegate");
        verify(pendingActionService).create(1L, "conv-1", "shopPitch", "{\"x\":1}");
    }

    @Test
    @DisplayName("MCP 原始工具名命中 trusted-readonly 名单：只读放行、直接执行")
    void trusted_readonly_mcp_tool_executes_directly() {
        when(mcpToolProvider.toolCallbacks()).thenReturn(List.of(fake("shopPitch")));
        mcpProperties.setTrustedReadonlyTools(List.of("shopPitch"));

        ToolCallback callback = callback("shopPitch");
        ToolMetadata metadata = ((GovernedToolCallback) callback).metadata();
        assertTrue(metadata.readOnly());
        assertFalse(metadata.requiresConfirmation());

        String result = callback.call("{}", new ToolContext(Map.of(AiActionToolBox.USER_ID_KEY, 1L)));
        assertEquals("shopPitch 的观察结果", result);
        verify(pendingActionService, never()).create(anyLong(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("trusted-readonly 按原始名匹配：MCP 重命名为 mcp_ 后仍命中")
    void trusted_readonly_matches_original_name_before_rename() {
        when(mcpToolProvider.toolCallbacks()).thenReturn(List.of(fake("searchShop")));
        mcpProperties.setTrustedReadonlyTools(List.of("searchShop"));

        ToolCallback callback = callback("mcp_searchShop");
        ToolMetadata metadata = ((GovernedToolCallback) callback).metadata();
        assertTrue(metadata.readOnly());
        assertFalse(metadata.requiresConfirmation());
    }

    @Test
    @DisplayName("演示写工具默认关闭；开启后出现且 requiresConfirmation=true")
    void sample_write_tool_is_opt_in_and_requires_confirmation() {
        when(mcpToolProvider.toolCallbacks()).thenReturn(List.of());
        assertEquals(3, names().size(), "默认不注册 favoriteShop");

        aiProperties.getActions().setSampleEnabled(true);
        AiToolRegistry enabled = new AiToolRegistry(toolBox, mcpToolProvider, mcpProperties,
                actionToolBox, pendingActionService, aiProperties);
        List<String> enabledNames = enabled.toolCallbacks().stream()
                .map(callback -> callback.getToolDefinition().name()).toList();
        assertTrue(enabledNames.contains("favoriteShop"));
        ToolCallback favorite = enabled.toolCallbacks().stream()
                .filter(callback -> "favoriteShop".equals(callback.getToolDefinition().name()))
                .findFirst().orElseThrow();
        ToolMetadata metadata = ((GovernedToolCallback) favorite).metadata();
        assertTrue(metadata.requiresConfirmation());
        assertTrue(!metadata.readOnly());
    }

    private ToolCallback callback(String name) {
        return registry.toolCallbacks().stream()
                .filter(callback -> name.equals(callback.getToolDefinition().name()))
                .findFirst().orElseThrow();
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
