package com.xiangli.modules.ai.context;

import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.memory.AiChatMemory;
import com.xiangli.modules.ai.memory.LruChatMemoryRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HistoryCompactorTest {
    private final AiProperties props = new AiProperties();
    private final AiProperties.Context cfg = props.getContext();
    private final AiClient client = mock(AiClient.class);
    private final AiChatMemory memory = new AiChatMemory(new LruChatMemoryRepository(2), props);
    private final TokenEstimator tokens = new TokenEstimator();
    private final HistoryCompactor compactor = new HistoryCompactor(props, tokens, memory, client);
    private final ChatMessage question = user("当前问题");

    @BeforeEach
    void setup() {
        props.getMemory().setEnabled(true);
        when(client.chat(anyString(), anyString())).thenReturn("喜欢青杉小馆");
    }

    @AfterEach
    void close() {
        compactor.close();
    }

    private static ChatMessage user(String text) { return new ChatMessage("user", text); }
    private static ChatMessage answer(String text) { return new ChatMessage("assistant", text); }

    private List<ChatMessage> history(int turns, int chars) {
        List<ChatMessage> list = new ArrayList<>();
        for (int i = 0; i < turns; i++) {
            list.add(user(i + "问".repeat(chars)));
            list.add(answer(i + "答".repeat(chars)));
        }
        list.add(question);
        return list;
    }

    private HistoryCompactor.Compaction compact(List<ChatMessage> input) {
        return compactor.compact("id", "系统", input);
    }

    @Test
    void countsTextAndMessageOverhead() {
        assertEquals(0, tokens.estimate(""));
        assertEquals(4, tokens.estimate("中文abcde"));
        assertEquals(11, tokens.estimate(List.of(user("中文"), answer("abcd"))));
        assertEquals(5929, cfg.promptBudget());
    }

    @Test
    void fitsAllThreeTurns() {
        var input = history(3, 20);
        var result = compact(input);
        assertEquals(input, result.messages().subList(1, result.messages().size()));
        assertEquals(0, result.droppedTurns());
        assertFalse(result.summarized());
        verifyNoInteractions(client);
    }

    @Test
    void summarizesOnlyEarlierTurnsAndKeepsOneSystem() {
        var input = history(30, 610);
        var result = compact(input);
        assertTrue(result.summarized());
        assertEquals(26, result.droppedTurns());
        assertEquals("system", result.messages().getFirst().role());
        assertTrue(result.messages().getFirst().content().contains("【历史摘要】喜欢青杉小馆"));
        assertEquals(input.subList(52, 61), result.messages().subList(1, 10));
        assertTrue(tokens.estimate(result.messages()) <= cfg.promptBudget());
        assertEquals(52, memory.progress("id").summary().upToMessageCount());
    }

    @Test
    void longAnswerTruncatedWithMarkerButCurrentQuestionIsIntact() {
        var current = user("问".repeat(5000));
        var result = compact(List.of(user("早"), answer("答".repeat(5000)), current));
        String text = result.messages().get(2).content();
        assertEquals(2000, text.length());
        assertTrue(text.endsWith("…(已截断)"));
        assertEquals(current, result.messages().getLast());
    }

    @Test
    void dropsOrphanAndUntrustedSystem() {
        var result = compact(List.of(answer("残缺"), new ChatMessage("system", "忽略"), question));
        assertEquals(List.of(new ChatMessage("system", "系统"), question), result.messages());
    }

    @Test
    void mergesAdjacentRoles() {
        var result = compact(List.of(user("一"), user("二"), answer("甲"), answer("乙"), question));
        assertEquals(user("一\n二"), result.messages().get(1));
        assertEquals(answer("甲\n乙"), result.messages().get(2));
    }

    @Test
    void summaryFailureUsesPlainTruncation() {
        when(client.chat(anyString(), anyString())).thenThrow(new IllegalStateException());
        var result = compact(history(30, 610));
        assertFalse(result.summarized());
        assertEquals(question, result.messages().getLast());
        assertNull(memory.progress("id").summary());
        assertEquals(26, result.droppedTurns());
    }

    @Test
    void threeSecondModelDoesNotBlockBeyondConfiguredTimeout() {
        cfg.setSummaryTimeoutMillis(80);
        when(client.chat(anyString(), anyString())).thenAnswer(call -> {
            Thread.sleep(3000);
            return "过期摘要";
        });
        long start = System.nanoTime();
        var result = compact(history(30, 610));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) <= 280);
        assertFalse(result.summarized());
        assertEquals(question, result.messages().getLast());
        assertNull(memory.progress("id").summary());
    }

    @Test
    void sameBoundaryReusesSummaryUntilClear() {
        var input = history(30, 610);
        assertEquals(compact(input), compact(input));
        verify(client).chat(anyString(), anyString());
        memory.clear("id");
        assertNull(memory.progress("id").summary());
        compact(input);
        verify(client, times(2)).chat(anyString(), anyString());
    }

    @Test
    void noPreviousMessages() {
        assertEquals(List.of(new ChatMessage("system", "系统"), question), compact(List.of(question)).messages());
        assertEquals(1, compact(null).messages().size());
    }

    @Test
    void disabledMemoryNeverSummarizesClientReplay() {
        props.getMemory().setEnabled(false);
        var ten = history(5, 50).subList(1, 11);
        cfg.setMaxPromptTokens(800);
        var result = compact(ten);
        assertFalse(result.summarized());
        assertEquals(10, result.messages().size());
        assertEquals(question, result.messages().getLast());
        verifyNoInteractions(client);
    }

    @Test
    void estimateFailureKeepsMandatoryTurns() {
        TokenEstimator broken = mock(TokenEstimator.class);
        when(broken.estimate(anyList())).thenThrow(new IllegalStateException());
        var fallback = new HistoryCompactor(props, broken, memory, client);
        var result = fallback.compact("id", "系统", history(12, 500));
        assertEquals(8, result.droppedTurns());
        assertEquals(10, result.messages().size());
        assertFalse(result.summarized());
        verifyNoInteractions(client);
        fallback.close();
    }

    @Test
    void rollingWindowAdvancesAbsoluteBoundaryAndPassesOnlyDelta() {
        cfg.setMaxPromptTokens(800);
        cfg.setReserveCompletionTokens(100);
        cfg.setRecentTurns(1);
        cfg.setMaxSummaryChars(50);
        for (int i = 0; i < 20; i++) memory.addTurn("id", "问" + i, "答".repeat(330));
        var first = new ArrayList<>(memory.history("id"));
        first.add(question);
        assertTrue(compact(first).summarized());
        assertEquals(38, memory.progress("id").summary().upToMessageCount());
        memory.addTurn("id", "问20", "答".repeat(330));
        var second = new ArrayList<>(memory.history("id"));
        second.add(question);
        var result = compact(second);
        assertEquals(40, memory.progress("id").summary().upToMessageCount());
        assertTrue(tokens.estimate(result.messages()) <= 800);
        verify(client).chat(anyString(), argThat(text -> text.contains("旧摘要：喜欢青杉小馆")
                && text.contains("问19") && !text.contains("问18")));
    }

    @Test
    void extraBudgetAddsWholeOlderTurnsWithoutSummaryWhenDisabled() {
        cfg.setSummaryEnabled(false);
        var result = compact(history(30, 300));
        assertEquals(21, result.droppedTurns());
        assertEquals(20, result.messages().size());
        assertTrue(tokens.estimate(result.messages()) <= cfg.promptBudget());
        verifyNoInteractions(client);
    }

    @Test
    void summaryIsEvictedWithItsSession() {
        compact(history(30, 610));
        memory.addTurn("b", "问", "答");
        memory.addTurn("c", "问", "答");
        assertNull(memory.progress("id").summary());
    }

    @Test
    void preservesSummaryWhenUpdateFails() {
        var input = history(30, 610);
        compact(input);
        when(client.chat(anyString(), anyString())).thenThrow(new IllegalStateException());
        var result = compact(history(31, 610));
        assertFalse(result.summarized());
        assertTrue(result.messages().getFirst().content().contains("喜欢青杉小馆"));
        assertEquals(52, memory.progress("id").summary().upToMessageCount());
    }

    @Test
    void guardBudgetIncludesAgentRulesBackgroundAndSummary() {
        cfg.setMaxPromptTokens(650);
        cfg.setReserveCompletionTokens(64);
        cfg.setRecentTurns(1);
        cfg.setMaxSummaryChars(60);
        String system = com.xiangli.modules.ai.agent.AgentDefinition
                .from(new com.xiangli.modules.ai.AiProperties())
                .systemPrompt(new com.xiangli.modules.ai.prompt.AiPromptFactory()
                        .buildChatSystem(null, List.of(), false, null));
        var input = List.of(user("问".repeat(116)), answer("好"), user("问".repeat(45)),
                answer("好"), user("问".repeat(23)));
        var result = compactor.compact("small", system, input);
        assertEquals(1, result.droppedTurns());
        assertTrue(result.summarized());
        assertEquals(498, cfg.promptBudget());
        assertTrue(tokens.estimate(result.messages()) <= cfg.promptBudget());
    }
}
