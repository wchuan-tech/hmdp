package com.xiangli.modules.ai.router;

import cn.hutool.core.util.StrUtil;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 意图路由：决定一个对话请求走哪条路径。
 * <p>
 * 用规则而不是「让模型先分类」：
 * <ul>
 *   <li>分类本身要一次模型调用，简单问题等于多花一倍钱和延迟；</li>
 *   <li>没配 Key 时也要能用（模型分类直接失效）；</li>
 *   <li>规则可解释、可测试，出了问题能一眼看出为什么走了某条路。</li>
 * </ul>
 * 前端可以通过 {@code mode} 强制指定，方便演示和排查。
 */
@Component
public class AiIntentRouter {

    /** 出现这些词，说明问题需要拆步骤（规划行程、对比、攻略） */
    private static final List<String> PLAN_WORDS = List.of(
            "规划", "安排", "行程", "攻略", "计划", "路线", "步骤",
            "对比", "比较", "分别", "一日游", "两天", "三天", "一周");

    /** 出现这些词，说明必须查库才能答（推荐、评分、营业时间、券） */
    private static final List<String> AGENT_WORDS = List.of(
            "推荐", "附近", "哪家", "哪些", "有没有", "多少钱", "人均",
            "评分", "好评", "优惠券", "地址", "营业", "几点", "营业时间",
            "好吃", "值得", "适合", "排队", "人均消费");

    /**
     * 判断路由。
     *
     * @param text         用户最后一句话
     * @param modeOverride 前端指定的 mode（可空）
     */
    public Decision decide(String text, String modeOverride) {
        AiRoute forced = AiRoute.from(modeOverride);
        if (forced != null) {
            return new Decision(forced, "前端指定 mode=" + modeOverride.trim());
        }
        if (StrUtil.isBlank(text)) {
            return new Decision(AiRoute.SIMPLE, "空问题");
        }

        int questions = countChar(text, '?') + countChar(text, '？');
        String planHit = firstHit(text, PLAN_WORDS);
        if (questions >= 2 || planHit != null) {
            return new Decision(AiRoute.PLAN_EXECUTE,
                    questions >= 2 ? "包含 " + questions + " 个问句" : "命中规划词「" + planHit + "」");
        }

        String agentHit = firstHit(text, AGENT_WORDS);
        if (agentHit != null) {
            return new Decision(AiRoute.AGENT, "命中查询词「" + agentHit + "」");
        }
        return new Decision(AiRoute.SIMPLE, "无多步骤/查询特征");
    }

    private static String firstHit(String text, List<String> words) {
        for (String word : words) {
            if (text.contains(word)) {
                return word;
            }
        }
        return null;
    }

    private static int countChar(String text, char c) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == c) {
                count++;
            }
        }
        return count;
    }

    /** 路由结果 + 判断依据（写进日志和返回的 steps，便于排查） */
    public record Decision(AiRoute route, String reason) {
    }
}
