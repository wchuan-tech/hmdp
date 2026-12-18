package com.xiangli.modules.ai.agent;

import com.xiangli.modules.ai.AiProperties;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 上下文缓存前缀契约：规则稳定在前，动态内容在末尾且不污染静态段。 */
class PromptCachePrefixTest {

    @Test
    void stable_instructions_prefix_with_dynamic_context_at_end() {
        AgentDefinition definition = AgentDefinition.from(new AiProperties());

        String first = definition.systemPrompt("当前店铺：店A");
        String second = definition.systemPrompt("检索结果：店B");

        assertTrue(first.startsWith(definition.instructions()));
        assertTrue(second.startsWith(definition.instructions()));
        assertEquals(definition.instructions(), first.substring(0, definition.instructions().length()));
        assertTrue(first.endsWith("当前店铺：店A"));
        assertTrue(second.endsWith("检索结果：店B"));
        assertFalse(definition.instructions().matches("(?s).*\\b20\\d\\d-\\d\\d-\\d\\d\\b.*"),
                "静态规则里不能出现日期/时间戳");
        assertFalse(definition.instructions().contains("随机"), "静态规则里不能出现随机内容");
    }
}
