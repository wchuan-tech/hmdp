package com.xiangli.modules.ai.agent.action;

/**
 * 待人工确认的工具动作。TTL 5 分钟（可配置，默认 300 秒）。
 * {@code args} 保留模型给出的原始 JSON 字符串，展示和确认时不能改写。
 */
public record PendingAction(String id,
                            Long userId,
                            String conversationId,
                            String toolName,
                            String args,
                            long createdAt,
                            long expiresAt) {
}
