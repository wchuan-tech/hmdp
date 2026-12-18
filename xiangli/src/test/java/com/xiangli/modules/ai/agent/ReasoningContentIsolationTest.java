package com.xiangli.modules.ai.agent;

import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.agent.guard.OutputGuard;
import com.xiangli.modules.ai.dto.AiResponseMetadata;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.memory.AiChatMemory;
import com.xiangli.modules.ai.memory.LruChatMemoryRepository;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * reasoning_content 防泄漏单测（mock ChatResponse metadata）：
 * 即使 Spring AI 把 reasoningContent 放进 AssistantMessage properties，
 * 也不能进入 metadata 字段、reply/steps、会话记忆。
 */
class ReasoningContentIsolationTest {

    @Test
    void reasoning_content_never_leaks_to_metadata_reply_steps_or_memory() {
        ChatResponse response = responseWithReasoning("这是最终回答", "SECRET_REASONING_CONTENT");
        AiProperties properties = new AiProperties();
        AiClient aiClient = mock(AiClient.class);
        OutputGuard guard = mock(OutputGuard.class);
        when(guard.enabled()).thenReturn(false);
        when(aiClient.chatWithTools(anyList(), anyList(), anyMap())).thenReturn(response);

        AgentLoopFlow flow = new AgentLoopFlow(aiClient, properties, guard, List.<ToolCallback>of());
        FlowResult result = flow.run(List.of(new ChatMessage("user", "问个问题")), "system");

        assertEquals("这是最终回答", result.reply());
        assertFalse(result.steps().toString().contains("SECRET_REASONING_CONTENT"));
        assertFalse(result.metadata().toString().contains("SECRET_REASONING_CONTENT"));

        AiResponseMetadata metadata = AiClient.responseMetadata(response);
        assertEquals(2, metadata.reasoningTokens(), "只保留推理 token 计数，不保留推理文本");
        assertEquals(4, metadata.promptCacheHitTokens());
        assertEquals(6, metadata.promptCacheMissTokens());
        assertFalse(metadata.toString().contains("SECRET_REASONING_CONTENT"));

        AiChatMemory memory = new AiChatMemory(new LruChatMemoryRepository(10), properties);
        memory.addTurn("c1", "问个问题", result.reply());
        assertFalse(memory.history("c1").toString().contains("SECRET_REASONING_CONTENT"));
        assertTrue(memory.history("c1").stream().anyMatch(message -> message.content().contains("这是最终回答")));
    }

    private static ChatResponse responseWithReasoning(String content, String reasoning) {
        AssistantMessage assistant = AssistantMessage.builder()
                .content(content)
                .properties(Map.of("reasoningContent", reasoning))
                .build();
        Generation generation = new Generation(assistant,
                ChatGenerationMetadata.builder().finishReason("STOP").build());
        // OpenAiApi.Usage 构造顺序是 completionTokens, promptTokens, totalTokens
        OpenAiApi.Usage nativeUsage = new OpenAiApi.Usage(5, 10, 15,
                new OpenAiApi.Usage.PromptTokensDetails(null, 4),
                new OpenAiApi.Usage.CompletionTokenDetails(2, null, null, null));
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .usage(new DefaultUsage(10, 5, 15, nativeUsage))
                .build();
        return ChatResponse.builder()
                .generations(List.of(generation))
                .metadata(metadata)
                .build();
    }
}
