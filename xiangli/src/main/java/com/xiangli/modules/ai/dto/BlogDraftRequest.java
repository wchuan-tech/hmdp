package com.xiangli.modules.ai.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 生成探店笔记草稿的请求。
 *
 * @param shopId   关联店铺 id，必填
 * @param keywords 用户给的关键词，例如「适合带娃、性价比高」，可为空
 * @param style    语气风格，例如「轻松」「专业」「种草」，可为空
 */
public record BlogDraftRequest(
        @NotNull(message = "店铺 id 不能为空") Long shopId,
        @Size(max = 50, message = "关键词不能超过 50 个字") String keywords,
        @Size(max = 20, message = "风格不能超过 20 个字") String style) {
}
