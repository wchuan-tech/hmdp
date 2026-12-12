package com.xiangli.modules.ai.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;

/**
 * 按需连接 MCP server，把它暴露的工具接进 Agent。
 * <p>
 * 几个刻意的选择：
 * <ul>
 *   <li><b>懒加载</b>：第一次真的要用工具时才连接，应用启动不依赖外部进程；</li>
 *   <li><b>失败只降级</b>：连不上就记 warn 并返回空列表，本次对话用本地工具继续；</li>
 *   <li><b>失败后冷却 60 秒</b>：避免 server 挂掉后每个请求都卡满 5 秒超时；</li>
 *   <li><b>超时 5 秒</b>：握手 + 请求都限时，防止一个坏 server 拖死聊天。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class McpToolProvider {

    private static final long RETRY_BACKOFF_MILLIS = 60_000L;

    private final McpClientProperties properties;
    private final ObjectMapper objectMapper;

    /** null 表示尚未成功连接；空列表表示连过但失败/无工具 */
    private volatile List<ToolCallback> cached;

    private volatile long lastFailureAt;

    private volatile McpSyncClient client;

    /**
     * 取 MCP 工具；未启用、连不上、没有工具时都返回空列表，绝不抛异常。
     */
    public List<ToolCallback> toolCallbacks() {
        if (!properties.isEnabled()) {
            return List.of();
        }
        List<ToolCallback> current = cached;
        if (current != null) {
            return current;
        }
        if (System.currentTimeMillis() - lastFailureAt < RETRY_BACKOFF_MILLIS) {
            return List.of();
        }
        synchronized (this) {
            if (cached != null) {
                return cached;
            }
            if (System.currentTimeMillis() - lastFailureAt < RETRY_BACKOFF_MILLIS) {
                return List.of();
            }
            cached = connect();
            return cached;
        }
    }

    private List<ToolCallback> connect() {
        if (properties.getCommand() == null || properties.getCommand().isBlank()) {
            log.warn("MCP 已开启但没有配置 command，跳过");
            return List.of();
        }
        try {
            ServerParameters params = ServerParameters.builder(properties.getCommand())
                    .args(properties.getArgs())
                    .env(properties.getEnv())
                    .build();
            StdioClientTransport transport = new StdioClientTransport(params, new JacksonMcpJsonMapper(objectMapper));
            transport.setStdErrorHandler(line -> log.debug("MCP stderr: {}", line));

            McpSyncClient syncClient = McpClient.sync(transport)
                    .requestTimeout(Duration.ofSeconds(Math.max(1, properties.getRequestTimeoutSeconds())))
                    .initializationTimeout(Duration.ofSeconds(Math.max(1, properties.getInitializationTimeoutSeconds())))
                    .build();
            syncClient.initialize();
            this.client = syncClient;

            List<ToolCallback> callbacks = List.of(new SyncMcpToolCallbackProvider(syncClient).getToolCallbacks());
            log.info("MCP 已连接：command={}，工具 {} 个", properties.getCommand(), callbacks.size());
            return callbacks;
        } catch (Exception e) {
            lastFailureAt = System.currentTimeMillis();
            log.warn("MCP 连接失败，本次不接入外部工具（{} 秒后重试）：{}",
                    RETRY_BACKOFF_MILLIS / 1000, e.getMessage());
            return List.of();
        }
    }

    /** 应用关闭时杀掉子进程，避免留下孤儿进程 */
    @PreDestroy
    public void close() {
        McpSyncClient current = client;
        if (current != null) {
            try {
                current.close();
            } catch (Exception e) {
                log.debug("关闭 MCP 客户端失败：{}", e.getMessage());
            }
        }
    }
}
