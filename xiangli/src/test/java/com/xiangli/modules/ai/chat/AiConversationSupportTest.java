package com.xiangli.modules.ai.chat;

import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.context.HistoryCompactor;
import com.xiangli.modules.ai.context.TokenEstimator;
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

class AiConversationSupportTest {

    private AiChatMemory chatMemory;
    private AiConversationSupport support;

    @BeforeEach
    void setUp() {
        chatMemory = mock(AiChatMemory.class);
        support = new AiConversationSupport(chatMemory, new AiProperties());
    }

    @Test
    void filtersRolesAndLimitsOnlyHistory() {
        List<ChatMessage> raw = new ArrayList<>();
        raw.add(null);
        raw.add(new ChatMessage("user", "   "));
        raw.add(new ChatMessage("system", "忽略"));
        raw.add(new ChatMessage("user", "长".repeat(3000)));
        raw.add(new ChatMessage("assistant", "答"));
        raw.add(new ChatMessage("user", "新".repeat(3000)));
        var safe = support.sanitize(raw);
        assertEquals(3, safe.size());
        assertEquals(2000, safe.getFirst().content().length());
        assertEquals(3000, safe.getLast().content().length());
    }

    @Test
    void historyIsLimitedByBudgetNotMessageCount() {
        List<ChatMessage> raw = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            raw.add(new ChatMessage("user", "问题" + i));
            raw.add(new ChatMessage("assistant", "回答" + i));
        }
        raw.add(new ChatMessage("user", "新问题"));
        var safe = support.sanitize(raw);
        assertEquals(31, safe.size());
        var props = new AiProperties();
        var compactor = new HistoryCompactor(props, new TokenEstimator(), chatMemory, null);
        assertEquals(32, compactor.compact(null, "系统", safe).messages().size());
        props.getContext().setMaxPromptTokens(1100);
        assertTrue(compactor.compact(null, "系统", safe).droppedTurns() > 0);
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
        assertEquals(3, merged2.size());
        assertEquals("上一句\n新一句", merged2.getLast().content());
    }
}
