package com.xiangli.modules.ai.router;

import cn.hutool.core.util.StrUtil;

/**
 * 对话请求的三条处理路径。
 *
 * <ul>
 *   <li>{@link #SIMPLE}：一次调用直接回答，适合寒暄、闲聊、看当前店铺这类问题；</li>
 *   <li>{@link #AGENT}：模型可以在「思考 → 调工具 → 看结果」之间循环若干次，
 *       适合“推荐附近评分高的店”这种必须先查库的问题；</li>
 *   <li>{@link #PLAN_EXECUTE}：先让模型给出子任务列表，再逐个执行，最后汇总，
 *       适合“规划一天行程 / 对比两家店 / 分几步做”的复合问题。</li>
 * </ul>
 */
public enum AiRoute {

    SIMPLE("简单回答"),
    AGENT("单 Agent 循环"),
    PLAN_EXECUTE("Plan-And-Execute");

    private final String label;

    AiRoute(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    /**
     * 解析前端传入的 mode，允许 auto/simple/agent/plan。
     *
     * @return 无法识别时返回 null，表示交给规则自动判断
     */
    public static AiRoute from(String raw) {
        if (StrUtil.isBlank(raw)) {
            return null;
        }
        return switch (raw.trim().toLowerCase()) {
            case "simple" -> SIMPLE;
            case "agent" -> AGENT;
            case "plan", "plan_execute", "plan-execute", "planandexecute" -> PLAN_EXECUTE;
            default -> null;
        };
    }
}
