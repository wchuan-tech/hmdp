package com.xiangli.modules.content.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 评论展示对象：在评论实体上补充作者信息，并把回复挂在父评论下。
 */
@Data
public class CommentDTO {

    private Long id;
    private Long userId;
    private String nickName;
    private String icon;

    private Long blogId;
    private String blogTitle;
    private Long shopId;
    private String shopName;
    private Long parentId;
    private Long answerId;
    /** 被回复人的昵称，用于展示「回复 @xxx」 */
    private String answerName;

    private String content;
    private Integer liked;
    private Boolean isLiked;
    private LocalDateTime createTime;

    private List<CommentDTO> replies = new ArrayList<>();
}
