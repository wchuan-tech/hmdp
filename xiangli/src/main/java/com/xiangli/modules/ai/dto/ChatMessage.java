package com.xiangli.modules.ai.dto;

import com.xiangli.modules.user.entity.User;

/**
 * 对话中的一条消息。
 *
 * @param role    user 或 assistant（system 由后端拼，不接受前端传）
 * @param content 内容
 */
public record ChatMessage(String role, String content) {
}
