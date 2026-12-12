package com.xiangli.modules.content.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 新增店铺评价的请求体。
 */
@Data
public class ShopCommentForm {

    @NotNull(message = "店铺 id 不能为空")
    private Long shopId;

    /** 关联的我的探店笔记 id */
    private Long blogId;

    @NotBlank(message = "评价内容不能为空")
    @Size(max = 255, message = "评价不能超过 255 个字")
    private String content;
}
