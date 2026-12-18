package com.xiangli.modules.ai.dto;

/**
 * 对话中的一条消息。
 *
 * @param role    user 或 assistant（system 由后端拼，不接受前端传）
 * @param content 内容
 */
public record ChatMessage(String role, String content) {
    /** 按 Unicode 码点裁剪历史，标记也算入上限。当前问题不调用本方法。 */
    public ChatMessage limited(int maxChars) {
        String marker = "…(已截断)";
        int limit = Math.max(1, maxChars);
        if (content.codePointCount(0, content.length()) <= limit) return this;
        if (limit <= marker.length()) return new ChatMessage(role, marker.substring(0, limit));
        int end = content.offsetByCodePoints(0, limit - marker.length());
        return new ChatMessage(role, content.substring(0, end) + marker);
    }
}
