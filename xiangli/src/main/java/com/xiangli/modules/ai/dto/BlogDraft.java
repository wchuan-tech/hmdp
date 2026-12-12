package com.xiangli.modules.ai.dto;

/**
 * 探店笔记草稿。
 *
 * @param title    标题
 * @param content  正文
 * @param fallback 是否走了规则兜底（没有 Key / 调用失败时为 true）
 * @param note     给前端看的提示，例如「未配置 AI Key，已使用模板」
 */
public record BlogDraft(String title, String content, boolean fallback, String note) {
}
