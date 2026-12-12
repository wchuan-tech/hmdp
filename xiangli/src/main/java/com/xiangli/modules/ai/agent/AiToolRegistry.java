package com.xiangli.modules.ai.agent;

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
 * 三条规则：
 * <ul>
 *   <li><b>本地优先</b>：同名时保留本地工具，MCP 侧改名为 {@code mcp_原名}；</li>
 *   <li><b>不静默覆盖</b>：改名会打 warn 日志，排查时能看出发生了什么；</li>
 *   <li><b>总量有上限</b>：最多 20 个，超出按「本地 → MCP」顺序截断并告警，
 *       防止某个 server 一次暴露上百个工具把 prompt 撑爆。</li>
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

    private volatile List<ToolCallback> localCallbacks;

    /** 当前可用的全部工具（本地 + MCP），顺序稳定：本地在前 */
    public List<ToolCallback> toolCallbacks() {
        List<ToolCallback> merged = new ArrayList<>(local());
        Set<String> names = new HashSet<>();
        for (ToolCallback callback : merged) {
            names.add(nameOf(callback));
        }

        for (ToolCallback callback : mcpToolProvider.toolCallbacks()) {
            String name = nameOf(callback);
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
            merged.add(new McpToolCallbackAdapter(callback, finalName));
        }

        if (merged.size() > MAX_TOOLS) {
            log.warn("工具总数 {} 超过上限 {}，只保留前 {} 个", merged.size(), MAX_TOOLS, MAX_TOOLS);
            return List.copyOf(merged.subList(0, MAX_TOOLS));
        }
        return List.copyOf(merged);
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
