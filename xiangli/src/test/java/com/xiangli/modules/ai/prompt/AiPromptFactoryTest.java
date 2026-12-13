package com.xiangli.modules.ai.prompt;

import com.xiangli.modules.shop.entity.Shop;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 提示词工厂测试：评分换算的边界。
 * <p>
 * prompt 文本本身不做断言——它是行为的一部分，改文案应当是显式修改而不是被测试锁死；
 * 这里只验证纯函数。
 */
class AiPromptFactoryTest {

    private final AiPromptFactory factory = new AiPromptFactory();

    @Test
    @DisplayName("score10：null 未知、45 → 4.5、0 → 0.0")
    void score10_boundaries() {
        assertEquals("未知", factory.score10(new Shop()));

        Shop scored = new Shop();
        scored.setScore(45);
        assertEquals("4.5", factory.score10(scored));

        Shop zero = new Shop();
        zero.setScore(0);
        assertEquals("0.0", factory.score10(zero));
    }

    @Test
    @DisplayName("buildChatSystem：看单店时只带当前店信息")
    void chat_system_with_current_shop() {
        Shop current = new Shop();
        current.setName("测试店");
        current.setArea("临桂");
        current.setScore(42);

        String prompt = factory.buildChatSystem(current, null, false, null);

        assertTrue(prompt.contains("用户当前正在浏览这家店：测试店"));
        assertTrue(prompt.contains("评分 4.2"));
    }
}
