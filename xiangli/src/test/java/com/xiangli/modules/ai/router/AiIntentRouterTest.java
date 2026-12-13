package com.xiangli.modules.ai.router;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 意图路由的单元测试。
 * <p>
 * 路由是纯规则的，没有外部依赖，所以用例可以写得很直接：
 * 同一句话在不同特征下应该落到哪条路径、前端强制 mode 是否优先于规则。
 */
class AiIntentRouterTest {

    private final AiIntentRouter router = new AiIntentRouter();

    @Test
    @DisplayName("寒暄没有查询特征：走简单回答")
    void greeting_goes_simple() {
        AiIntentRouter.Decision decision = router.decide("你好", null);

        assertEquals(AiRoute.SIMPLE, decision.route());
        assertTrue(decision.reason().contains("无多步骤"));
    }

    @Test
    @DisplayName("含「推荐」：走单 Agent（需要查库）")
    void recommend_goes_agent() {
        assertEquals(AiRoute.AGENT, router.decide("推荐几家临桂评分高的店", null).route());
    }

    @Test
    @DisplayName("含「营业时间」：走单 Agent")
    void opening_hours_goes_agent() {
        assertEquals(AiRoute.AGENT, router.decide("这家店营业时间是几点", null).route());
    }

    @Test
    @DisplayName("两个问句：走 Plan-And-Execute")
    void two_questions_go_plan() {
        AiIntentRouter.Decision decision = router.decide("临桂一日游怎么安排？中午吃什么？", null);

        assertEquals(AiRoute.PLAN_EXECUTE, decision.route());
        assertTrue(decision.reason().contains("2 个问句"));
    }

    @Test
    @DisplayName("含规划词「规划」：走 Plan-And-Execute")
    void plan_word_goes_plan() {
        assertEquals(AiRoute.PLAN_EXECUTE, router.decide("帮我规划一下周末行程", null).route());
    }

    @Test
    @DisplayName("含「对比」：走 Plan-And-Execute")
    void compare_word_goes_plan() {
        assertEquals(AiRoute.PLAN_EXECUTE, router.decide("帮我对比一下两家店", null).route());
    }

    @Test
    @DisplayName("前端 mode 优先于规则：simple 可以强制简单回答")
    void explicit_mode_wins() {
        AiIntentRouter.Decision decision = router.decide("推荐几家评分高的店", "simple");

        assertEquals(AiRoute.SIMPLE, decision.route());
        assertTrue(decision.reason().contains("mode=simple"));
    }

    @Test
    @DisplayName("前端 mode 大小写不敏感，plan 走 Plan-And-Execute")
    void mode_is_case_insensitive() {
        assertEquals(AiRoute.PLAN_EXECUTE, router.decide("你好", "PLAN").route());
    }

    @Test
    @DisplayName("无法识别的 mode：忽略，按规则判定")
    void unknown_mode_falls_back_to_rules() {
        assertEquals(AiRoute.SIMPLE, router.decide("你好", "unknown-mode").route());
    }

    @Test
    @DisplayName("空问题：走简单回答，不抛异常")
    void blank_text_goes_simple() {
        assertEquals(AiRoute.SIMPLE, router.decide("   ", null).route());
        assertEquals(AiRoute.SIMPLE, router.decide(null, null).route());
    }
}
