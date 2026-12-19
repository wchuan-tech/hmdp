package com.xiangli.modules.ai.mcp;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 客户端配置，对应 {@code xiangli.ai.mcp.*}。
 * <p>
 * 默认关闭：MCP server 是外部进程/远端服务，接进来等于把它的能力等同于本机权限，
 * 不确定的场景不应该默认打开。
 * <p>
 * 这里没有复用 Spring AI 的 {@code spring.ai.mcp.client.*}：
 * 那套自动配置会在启动时建立连接，server 起不来就可能拖住应用启动。
 * 我们自己按需连接（第一次真的要用工具时才连），失败只降级不阻塞。
 */
@Data
@Component
@ConfigurationProperties(prefix = "xiangli.ai.mcp")
public class McpClientProperties {

    /** 总开关：关闭时不会启动任何外部进程，也不会加载任何工具 */
    private boolean enabled = false;

    /** 启动 MCP server 的命令，例如 node / npx / python */
    private String command = "";

    /** 传给命令的参数 */
    private List<String> args = new ArrayList<>();

    /** 额外环境变量 */
    private Map<String, String> env = new HashMap<>();

    /**
     * 只暴露这些 MCP 工具（匹配 MCP 声明的原始工具名，重命名前）。
     * 留空 = 不限制；exclude 优先级高于 include。
     */
    private List<String> includeTools = new ArrayList<>();

    /** 不暴露这些 MCP 工具（匹配 MCP 声明的原始工具名，重命名前） */
    private List<String> excludeTools = new ArrayList<>();

    /**
     * 可信只读 MCP 工具（按 MCP 声明的原始工具名匹配，重命名前）。
     * <p>
     * 默认空 = 所有 MCP 工具都按 fail-closed 处理，需要用户确认后才执行；
     * 只有确认不会产生写副作用的工具才应加入本名单。
     */
    private List<String> trustedReadonlyTools = new ArrayList<>();

    /** 单次请求超时（秒），默认 5 秒，避免一次工具调用拖死整个对话 */
    private int requestTimeoutSeconds = 5;

    /** 初始化握手超时（秒），默认 5 秒 */
    private int initializationTimeoutSeconds = 5;
}
