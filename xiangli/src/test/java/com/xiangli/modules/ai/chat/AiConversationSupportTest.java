package com.xiangli.modules.ai.chat;

import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.memory.AiChatMemory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 对话历史清洗测试：截断、条数上限、角色归一、空值过滤、最新用户发言。
 * <p>
 * 这些是拆分前 {@code AiServiceImpl.sanitize} 的行为，抽出来后逐条固化。
 */
class AiConversationSupportTest {

    private AiChatMemory chatMemory;
    private AiConversationSupport support;

    @BeforeEach
    void setUp() {
        chatMemory = mock(AiChatMemory.class);
        support = new AiConversationSupport(chatMemory);
    }

    @Test
    @DisplayName("sanitize：去空、角色归一、单条截断 500 字")
    void sanitize_filters_and_truncates() {
        List<ChatMessage> raw = new ArrayList<>();
        raw.add(null);
        raw.add(new ChatMessage("user", "  "));
        raw.add(new ChatMessage("system", "你是谁"));
        raw.add(new ChatMessage("user", "长".repeat(600)));

        List<ChatMessage> safe = support.sanitize(raw);

        assertEquals(2, safe.size());
        assertEquals("user", safe.get(0).role(), "非 assistant 的角色统一按 user");
        assertTrue(safe.get(1).content().length() <= 503, "长文本应被截断");
    }

    @Test
    @DisplayName("sanitize：最多保留最近 10 条")
    void sanitize_keeps_last_ten() {
        List<ChatMessage> raw = new ArrayList<>();
        for (int i = 1; i <= 15; i++) {
            raw.add(new ChatMessage("user", "问题" + i));
        }

        List<ChatMessage> safe = support.sanitize(raw);

        assertEquals(10, safe.size());
        assertEquals("问题6", safe.get(0).content());
        assertEquals("问题15", safe.get(9).content());
    }

    @Test
    @DisplayName("lastUserText：返回最后一条用户发言")
    void last_user_text() {
        List<ChatMessage> messages = List.of(
                new ChatMessage("user", "第一句"),
                new ChatMessage("assistant", "回答"),
                new ChatMessage("user", "第二句"));

        assertEquals("第二句", AiConversationSupport.lastUserText(messages));
        assertNull(AiConversationSupport.lastUserText(List.of(new ChatMessage("assistant", "只有回答"))));
    }

    @Test
    @DisplayName("mergeHistory：服务端历史 + 最新一句，重复的不再追加")
    void merge_history_appends_latest_once() {
        // 去重只比对「历史最后一条」：服务端记忆的最后一条就是最新用户发言时才不追加
        when(chatMemory.history("c1")).thenReturn(new ArrayList<>(List.of(
                new ChatMessage("user", "更早一句"),
                new ChatMessage("assistant", "上一答"),
                new ChatMessage("user", "上一句"))));

        List<ChatMessage> merged = support.mergeHistory("c1", "上一句");
        assertEquals(3, merged.size(), "与历史最后一条重复时不应重复追加");

        List<ChatMessage> merged2 = support.mergeHistory("c1", "新一句");
        assertEquals(4, merged2.size());
        assertEquals("新一句", merged2.get(3).content());
    }
}
