package com.xiangli.modules.ai.dto;

import com.xiangli.modules.user.entity.User;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 对话请求。
 *
 * @param messages 历史消息（前端只传 user / assistant，system 由后端拼）
 * @param shopId   当前所在的店铺 id，可选；带上后助手能结合这家店回答
 * @param mode     可选的强制路由：simple / agent / plan；不传则按规则自动判断
 */
public record ChatRequest(
        @Size(max = 20, message = "最多带 20 条历史消息") List<ChatMessage> messages,
        Long shopId,
        String mode) {
}
