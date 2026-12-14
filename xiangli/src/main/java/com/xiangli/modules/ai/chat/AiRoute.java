package com.xiangli.modules.ai.chat;

/**
 * 一次对话的**事后标签**，不再是事前路由。
 * <p>
 * L4 之后所有请求都走同一个 Agent，这里只用于告诉前端「这次有没有真的调工具」：
 * <ul>
 *   <li>{@link #SIMPLE}：模型没调工具，直接回答（前端不显示角标）；</li>
 *   <li>{@link #AGENT}：模型调过至少一次工具（前端显示「单 Agent 循环（N 步）」）。</li>
 * </ul>
 * 注意：不要再往这里加第三条路——那会把路由重新引进来。
 */
public enum AiRoute {
    SIMPLE,
    AGENT
}
