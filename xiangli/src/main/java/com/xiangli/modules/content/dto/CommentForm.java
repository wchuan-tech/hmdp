package com.xiangli.modules.content.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 新增评论/回复的请求体。
 */
@Data
public class CommentForm {

    @NotNull(message = "笔记 id 不能为空")
    private Long blogId;

    @NotBlank(message = "评论内容不能为空")
    @Size(max = 255, message = "评论不能超过 255 个字")
    private String content;

    /** 0 表示一级评论；回复时传被回复评论的 id */
    private Long parentId;

    /** 回复的评论 id；不传时等于 parentId */
    private Long answerId;
}
