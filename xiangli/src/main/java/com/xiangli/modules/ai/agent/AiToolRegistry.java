package com.xiangli.modules.ai.agent;

import com.xiangli.modules.ai.mcp.McpClientProperties;
import com.xiangli.modules.ai.mcp.McpToolCallbackAdapter;
import com.xiangli.modules.ai.mcp.McpToolProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 工具注册表：把本地工具与 MCP 工具合并成一份给 Agent 用。
 * <p>
 * 规则：
 * <ul>
 *   <li><b>本地优先</b>：同名时保留本地工具，MCP 侧改名为 {@code mcp_原名}；</li>
 *   <li><b>不静默覆盖</b>：改名会打 warn 日志，排查时能看出发生了什么；</li>
 *   <li><b>总量有上限</b>：最多 20 个，超出按「本地 → MCP」顺序截断并告警，
 *       防止某个 server 一次暴露上百个工具把 prompt 撑爆；</li>
 *   <li><b>MCP 可选过滤</b>：{@code xiangli.ai.mcp.include-tools} / {@code exclude-tools} 按 MCP
 *       声明的原始工具名过滤（重命名前）；include 非空才启用白名单，exclude 优先；两者为空保持现状；</li>
 *   <li><b>元数据封装</b>：每个回调都包成 {@link GovernedToolCallback}，本地与当前 MCP 工具默认
 *       {@code readOnly=true, requiresConfirmation=false}（确认逻辑尚未实现，将来加写工具前必须先做）。</li>
 * </ul>
 * 本地工具在第一次访问时构建一次；MCP 工具由 {@link McpToolProvider} 懒加载。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiToolRegistry {

    static final int MAX_TOOLS = 20;

    private final AiToolBox toolBox;
    private final McpToolProvider mcpToolProvider;
    private final McpClientProperties mcpProperties;

    private volatile List<ToolCallback> localCallbacks;

    /** 当前可用的全部工具（本地 + MCP），顺序稳定：本地在前 */
    public List<ToolCallback> toolCallbacks() {
        List<ToolCallback> merged = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (ToolCallback callback : local()) {
            String name = nameOf(callback);
            names.add(name);
            merged.add(new GovernedToolCallback(callback, ToolMetadata.readOnly(name)));
        }

        for (ToolCallback callback : mcpToolProvider.toolCallbacks()) {
            String name = nameOf(callback);
            if (!mcpAllowed(name)) {
                log.debug("MCP 工具 {} 被 include/exclude 名单过滤", name);
                continue;
            }
            String finalName = name;
            if (names.contains(finalName)) {
                finalName = "mcp_" + name;
                log.warn("MCP 工具 {} 与已有工具重名，重命名为 {}", name, finalName);
            }
            // 极端情况下前缀后仍冲突（比如本地本来就有 mcp_xxx），继续加后缀
            int suffix = 2;
            while (names.contains(finalName)) {
                finalName = "mcp_" + name + "_" + suffix++;
            }
            names.add(finalName);
            merged.add(new GovernedToolCallback(
                    new McpToolCallbackAdapter(callback, finalName), ToolMetadata.readOnly(finalName)));
        }

        if (merged.size() > MAX_TOOLS) {
            log.warn("工具总数 {} 超过上限 {}，只保留前 {} 个", merged.size(), MAX_TOOLS, MAX_TOOLS);
            return List.copyOf(merged.subList(0, MAX_TOOLS));
        }
        return List.copyOf(merged);
    }

    /**
     * MCP 名单过滤：按原始工具名精确匹配（去首尾空白）；exclude 优先；include 空 = 不限制。
     * 本地工具不受影响。
     */
    private boolean mcpAllowed(String name) {
        if (mcpProperties == null) {
            return true;
        }
        List<String> exclude = normalized(mcpProperties.getExcludeTools());
        if (exclude.contains(name)) {
            return false;
        }
        List<String> include = normalized(mcpProperties.getIncludeTools());
        return include.isEmpty() || include.contains(name);
    }

    private static List<String> normalized(List<String> values) {
        if (values == null) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                result.add(value.trim());
            }
        }
        return result;
    }

    private List<ToolCallback> local() {
        List<ToolCallback> current = localCallbacks;
        if (current == null) {
            synchronized (this) {
                if (localCallbacks == null) {
                    localCallbacks = List.of(MethodToolCallbackProvider.builder()
                            .toolObjects(toolBox)
                            .build()
                            .getToolCallbacks());
                }
                current = localCallbacks;
            }
        }
        return current;
    }

    private static String nameOf(ToolCallback callback) {
        return callback.getToolDefinition().name();
    }
}
