package com.xiangli.modules.ai.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 对话请求。
 *
 * @param messages       历史消息（前端只传 user / assistant，system 由后端拼）
 * @param shopId         当前所在的店铺 id，可选；带上后助手能结合这家店回答
 * @param mode           已废弃：统一走 Agent，传 plan 只会在 steps 里得到一条弃用提示；保留字段仅为兼容旧调用方
 * @param conversationId 可选的服务端会话 id；传了且开启记忆时，历史由服务端持有
 */
public record ChatRequest(
        @Size(max = 20, message = "最多带 20 条历史消息") List<ChatMessage> messages,
        Long shopId,
        String mode,
        @Size(max = 64, message = "会话 id 不能超过 64 个字符")
        @Pattern(regexp = "[A-Za-z0-9_-]*", message = "会话 id 只能包含字母、数字、下划线和短横线")
        String conversationId) {
}
