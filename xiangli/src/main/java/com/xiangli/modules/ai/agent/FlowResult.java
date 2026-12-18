package com.xiangli.modules.ai.agent;

import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.ai.dto.AiResponseMetadata;

import java.util.List;

/**
 * 单 Agent 执行结果。
 *
 * @author WChuan
 * @param reply     最终给用户的回答
 * @param steps     执行轨迹（前端展示「N 步」）
 * @param shops     过程中触达的店铺，用于生成可点击链接
 * @param toolCalls 实际执行的工具调用次数；上层据此把 route 标成 AGENT / SIMPLE
 */
public record FlowResult(String reply, List<String> steps, List<Shop> shops, int toolCalls,
                         AiResponseMetadata metadata) {
    public FlowResult(String reply, List<String> steps, List<Shop> shops, int toolCalls) {
        this(reply, steps, shops, toolCalls, null);
    }
}
