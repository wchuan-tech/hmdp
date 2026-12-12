package com.xiangli.modules.ai.agent;

import com.xiangli.modules.shop.entity.Shop;

import java.util.List;

/**
 * 复杂流程（Agent 循环 / Plan-And-Execute）的执行结果。
 *
 * @param reply 最终给用户的回答
 * @param steps 执行轨迹（前端可选展示，便于解释“它为什么这么答”）
 * @param shops 过程中触达的店铺，用于生成可点击链接
 */
public record FlowResult(String reply, List<String> steps, List<Shop> shops) {
}
