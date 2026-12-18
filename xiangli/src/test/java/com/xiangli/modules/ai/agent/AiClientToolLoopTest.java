package com.xiangli.modules.ai.agent;

import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiException;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.AiResponseMetadata;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link AiClient} 自己驱动工具循环后的行为测试。
 * <p>
 * 用脚本化 {@link ChatModel} 精确控制每一轮模型响应（含 native usage），
 * 配真实 {@link TracedToolCallingManager} + {@link AgentTrace} 覆盖：
 * 多轮工具轨迹、TOOL_LIMIT 终止指令、returnDirect、逐轮 native usage 聚合、
 * 可选成本字段缺失时的保守 null、预算兜底用量回传与并发隔离。
 */
class AiClientToolLoopTest {

    @Test
    @DisplayName("① 两轮工具调用：轨迹正确，逐轮缓存命中/未命中与 reasoning 累加进最终 metadata")
    void multi_round_tool_loop_aggregates_native_usage() {
        AtomicInteger executions = new AtomicInteger();
        ToolCallback callback = tool("searchShop", args -> {
            executions.incrementAndGet();
            return "查到 2 家店";
        });
        ScriptedChatModel model = scripted(
                toolCallResponse("searchShop", "{\"keyword\":\"火锅\"}", 100, 20, 60, 0),
                textResponse("查到了两家火锅店", 150, 30, 100, 5));
        MeterRegistry registry = new SimpleMeterRegistry();
        AgentTrace trace = newTrace(4);
        Map<String, Object> context = toolContext(trace);

        ChatResponse response = client(model, registry, traced(callback))
                .chatWithTools(ask(), List.of(callback), context);

        assertEquals("查到了两家火锅店", response.getResult().getOutput().getText());
        assertEquals(1, executions.get());
        assertEquals(1, trace.toolCalls());
        assertTrue(trace.steps().getFirst().contains("searchShop"));
        assertTrue(trace.steps().getFirst().contains("查到 2 家店"));

        assertEquals(2, model.prompts().size(), "模型应被调用两轮");
        List<Message> secondPrompt = model.prompts().get(1).getInstructions();
        assertEquals(4, secondPrompt.size(), "system + user + assistant tool_call + tool response");
        assertInstanceOf(AssistantMessage.class, secondPrompt.get(2));
        assertTrue(((AssistantMessage) secondPrompt.get(2)).hasToolCalls());
        assertEquals("查到 2 家店", lastToolResult(secondPrompt));

        AiResponseMetadata metadata = AiClient.responseMetadata(response);
        assertNotNull(metadata);
        assertEquals(250, metadata.promptTokens());
        assertEquals(50, metadata.completionTokens());
        assertEquals(300, metadata.totalTokens());
        assertEquals("STOP", metadata.finishReason());
        assertEquals(160, metadata.promptCacheHitTokens());
        assertEquals(90, metadata.promptCacheMissTokens());
        assertEquals(5, metadata.reasoningTokens());
        assertInstanceOf(OpenAiApi.Usage.class,
                response.getMetadata().getUsage().getNativeUsage(), "最终响应仍保留 native usage");

        AiResponseMetadata partial = partialOf(context);
        assertNotNull(partial);
        assertEquals(250, partial.promptTokens());

        // 指标按每轮模型调用累计，而不是只记最后一句；缓存/推理也要计入
        assertEquals(250.0, tokens(registry, "prompt"));
        assertEquals(50.0, tokens(registry, "completion"));
        assertEquals(160.0, tokens(registry, "prompt_cache_hit"));
        assertEquals(90.0, tokens(registry, "prompt_cache_miss"));
        assertEquals(5.0, tokens(registry, "reasoning"));
    }

    @Test
    @DisplayName("② 超过工具次数上限：仍先回填终止指令，再超限抛 TOOL_LIMIT；已发生调用写入兜底 metadata")
    void tool_limit_behaviour_and_partial_usage_are_preserved() {
        AtomicInteger executions = new AtomicInteger();
        ToolCallback callback = tool("searchShop", args -> {
            executions.incrementAndGet();
            return "查到 1 家店";
        });
        ScriptedChatModel model = scripted(
                toolCallResponse("searchShop", "{\"keyword\":\"火锅\"}", 10, 2, 4, 1),
                toolCallResponse("searchShop", "{\"keyword\":\"火锅\"}", 12, 2, 5, 1),
                toolCallResponse("searchShop", "{\"keyword\":\"火锅\"}", 14, 2, 6, 1));
        MeterRegistry registry = new SimpleMeterRegistry();
        AgentTrace trace = newTrace(1);
        Map<String, Object> context = toolContext(trace);
        AiClient client = client(model, registry, traced(callback));

        AiException error = assertThrows(AiException.class,
                () -> client.chatWithTools(ask(), List.of(callback), context));

        assertEquals("TOOL_LIMIT", error.getCode());
        assertEquals(1, executions.get(), "超过上限后不再真正执行工具");
        assertEquals(1, trace.toolCalls());
        assertEquals(3, model.prompts().size(), "第 3 轮仍会问模型，由 manager 抛 TOOL_LIMIT");

        List<Message> secondPrompt = model.prompts().get(1).getInstructions();
        assertEquals(4, secondPrompt.size());
        assertEquals("查到 1 家店", lastToolResult(secondPrompt), "第二次响应先回填真实工具结果");
        List<Message> thirdPrompt = model.prompts().get(2).getInstructions();
        assertEquals(6, thirdPrompt.size());
        assertEquals(TracedToolCallingManager.TERMINAL_TEXT, lastToolResult(thirdPrompt),
                "超限轮只回填终止指令，不执行工具");

        AiResponseMetadata partial = partialOf(context);
        assertNotNull(partial, "预算兜底必须带回已发生调用的累计用量");
        assertEquals(36, partial.promptTokens());
        assertEquals(6, partial.completionTokens());
        assertEquals(42, partial.totalTokens());
        assertEquals(15, partial.promptCacheHitTokens());
        assertEquals(21, partial.promptCacheMissTokens());
        assertEquals(3, partial.reasoningTokens());

        assertEquals(36.0, tokens(registry, "prompt"));
        assertEquals(6.0, tokens(registry, "completion"));
        assertEquals(15.0, tokens(registry, "prompt_cache_hit"));
        assertEquals(21.0, tokens(registry, "prompt_cache_miss"));
        assertEquals(3.0, tokens(registry, "reasoning"));
    }

    @Test
    @DisplayName("③ returnDirect：不再问第二轮，直接返回工具结果并保留本轮 usage")
    void return_direct_preserves_usage() {
        ToolCallback callback = directTool("searchShop", "工具直接结果");
        ScriptedChatModel model = scripted(toolCallResponse("searchShop", "{}", 40, 8, 25, 2));
        AgentTrace trace = newTrace(4);

        ChatResponse response = client(model, new SimpleMeterRegistry(), traced(callback))
                .chatWithTools(ask(), List.of(callback), toolContext(trace));

        assertEquals(1, model.prompts().size(), "returnDirect 后不再调用模型");
        assertEquals("工具直接结果", response.getResult().getOutput().getText());
        assertEquals(ToolExecutionResult.FINISH_REASON, response.getResult().getMetadata().getFinishReason());
        assertEquals(1, trace.toolCalls());

        AiResponseMetadata metadata = AiClient.responseMetadata(response);
        assertNotNull(metadata);
        assertEquals(40, metadata.promptTokens());
        assertEquals(8, metadata.completionTokens());
        assertEquals(48, metadata.totalTokens());
        assertEquals(25, metadata.promptCacheHitTokens());
        assertEquals(15, metadata.promptCacheMissTokens());
        assertEquals(2, metadata.reasoningTokens());
    }

    @Test
    @DisplayName("④ 任一轮缺缓存明细：只把缓存字段保持 null，reasoning 仍按完整轮次累加")
    void missing_cache_in_one_round_nulls_only_cache_fields() {
        ToolCallback callback = tool("searchShop", args -> "结果");
        ScriptedChatModel model = scripted(
                toolCallResponse("searchShop", "{}", 100, 20, 60, 2),
                textResponse("答案", 150, 30, null, 3));
        AgentTrace trace = newTrace(4);

        ChatResponse response = client(model, new SimpleMeterRegistry(), traced(callback))
                .chatWithTools(ask(), List.of(callback), toolContext(trace));

        AiResponseMetadata metadata = AiClient.responseMetadata(response);
        assertNotNull(metadata);
        assertEquals(250, metadata.promptTokens());
        assertEquals(50, metadata.completionTokens());
        assertNull(metadata.promptCacheHitTokens(), "有一轮没拿到缓存命中，聚合值保持 null");
        assertNull(metadata.promptCacheMissTokens(), "缓存未命中由命中数推导，一并保持 null");
        assertEquals(5, metadata.reasoningTokens(), "reasoning 两轮都拿到，正常累加");
    }

    @Test
    @DisplayName("⑤ 任一轮缺 reasoning：只把 reasoning 保持 null，缓存字段仍按完整轮次累加")
    void missing_reasoning_in_one_round_nulls_only_reasoning() {
        ToolCallback callback = tool("searchShop", args -> "结果");
        ScriptedChatModel model = scripted(
                toolCallResponse("searchShop", "{}", 100, 20, 60, null),
                textResponse("答案", 150, 30, 100, 3));
        AgentTrace trace = newTrace(4);

        ChatResponse response = client(model, new SimpleMeterRegistry(), traced(callback))
                .chatWithTools(ask(), List.of(callback), toolContext(trace));

        AiResponseMetadata metadata = AiClient.responseMetadata(response);
        assertNotNull(metadata);
        assertNull(metadata.reasoningTokens(), "有一轮没拿到 reasoning，聚合值保持 null");
        assertEquals(160, metadata.promptCacheHitTokens());
        assertEquals(90, metadata.promptCacheMissTokens());
    }

    @Test
    @DisplayName("⑥ 并发两请求：逐轮用量、轨迹互不串")
    void concurrent_tool_loops_are_isolated() throws Exception {
        ToolCallback callback = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name("searchShop").description("d").inputSchema("{}").build();
            }

            @Override
            public String call(String arguments) {
                return "结果-" + markerOf(arguments);
            }

            @Override
            public String call(String arguments, ToolContext toolContext) {
                // 轨迹由 TracedToolCallingManager 记录；工具本身只返回结果（与生产工具一致）
                return "结果-" + markerOf(arguments);
            }
        };
        ScriptedChatModel model = new ScriptedChatModel(prompt -> {
            List<Message> instructions = prompt.getInstructions();
            Message last = instructions.getLast();
            if (last instanceof ToolResponseMessage toolMessage) {
                String data = toolMessage.getResponses().getFirst().responseData();
                return textResponse("答复-" + data, 10, 2, 5, 1);
            }
            String marker = markerOf(instructions.getLast().getText());
            return toolCallResponse("searchShop", "marker=" + marker, 8, 1, 4, 0);
        });
        AiClient client = client(model, new SimpleMeterRegistry(), traced(callback));
        AgentTrace first = newTrace(4);
        AgentTrace second = newTrace(4);
        Map<String, Object> firstContext = toolContext(first);
        Map<String, Object> secondContext = toolContext(second);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<ChatResponse> firstCall = () -> client.chatWithTools(
                    List.of(Map.of("role", "user", "content", "marker=a")), List.of(callback), firstContext);
            Callable<ChatResponse> secondCall = () -> client.chatWithTools(
                    List.of(Map.of("role", "user", "content", "marker=b")), List.of(callback), secondContext);
            Future<ChatResponse> f1 = pool.submit(firstCall);
            Future<ChatResponse> f2 = pool.submit(secondCall);

            ChatResponse r1 = f1.get();
            ChatResponse r2 = f2.get();
            assertEquals("答复-结果-a", r1.getResult().getOutput().getText());
            assertEquals("答复-结果-b", r2.getResult().getOutput().getText());
            String diagnostic = "modelCalls=" + model.prompts().size()
                    + ", first steps=" + first.steps() + ", second steps=" + second.steps();
            assertEquals(1, first.toolCalls(), diagnostic);
            assertEquals(1, second.toolCalls(), diagnostic);
            assertTrue(first.steps().getFirst().contains("a"));
            assertTrue(second.steps().getFirst().contains("b"));
            assertEquals(18, AiClient.responseMetadata(r1).promptTokens());
            assertEquals(18, AiClient.responseMetadata(r2).promptTokens());
            assertEquals(3, partialOf(firstContext).completionTokens());
            assertEquals(3, partialOf(secondContext).completionTokens());
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- 辅助

    private static AiClient client(ScriptedChatModel model, MeterRegistry registry, ToolCallingManager manager) {
        return client(model, registry, manager, testProperties(4));
    }

    private static AiClient client(ScriptedChatModel model, MeterRegistry registry, ToolCallingManager manager,
                                   AiProperties properties) {
        @SuppressWarnings("unchecked")
        ObjectProvider<ChatClient.Builder> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(ChatClient.builder(model));
        return new AiClient(properties, provider, registry, manager);
    }

    private static AiProperties testProperties(int maxSteps) {
        AiProperties properties = new AiProperties();
        properties.setModel("deepseek-chat");
        properties.setApiKey("test-key"); // 仅用于通过 usable() 校验；本测试不会真正发起网络请求
        properties.setAgentMaxSteps(maxSteps);
        properties.setAgentTimeoutMillis(25_000);
        return properties;
    }

    private static TracedToolCallingManager traced(ToolCallback callback) {
        ToolCallbackResolver resolver = name -> callback;
        ToolCallingManager delegate = ToolCallingManager.builder()
                .observationRegistry(ObservationRegistry.NOOP)
                .toolCallbackResolver(resolver)
                .toolExecutionExceptionProcessor(new DefaultToolExecutionExceptionProcessor(false))
                .build();
        return new TracedToolCallingManager(delegate);
    }

    private static ToolCallback tool(String name, Function<String, String> impl) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(name).description("d").inputSchema("{}").build();
            }

            @Override
            public String call(String arguments) {
                return impl.apply(arguments);
            }
        };
    }

    private static ToolCallback directTool(String name, String result) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(name).description("d").inputSchema("{}").build();
            }

            @Override
            public ToolMetadata getToolMetadata() {
                return ToolMetadata.builder().returnDirect(true).build();
            }

            @Override
            public String call(String arguments) {
                return result;
            }
        };
    }

    private static AgentTrace newTrace(int maxCalls) {
        return new AgentTrace(maxCalls, System.currentTimeMillis() + 60_000);
    }

    private static Map<String, Object> toolContext(AgentTrace trace) {
        Map<String, Object> context = new HashMap<>();
        context.put(AgentTrace.KEY, trace);
        context.put(AiToolBox.SHOPS_KEY, trace.shops());
        return context;
    }

    private static List<Map<String, String>> ask() {
        return List.of(
                Map.of("role", "system", "content", "你是助手"),
                Map.of("role", "user", "content", "推荐几家火锅店"));
    }

    private static ScriptedChatModel scripted(ChatResponse... responses) {
        Deque<ChatResponse> queue = new ArrayDeque<>(List.of(responses));
        return new ScriptedChatModel(prompt -> {
            ChatResponse next = queue.poll();
            if (next == null) {
                throw new IllegalStateException("没有更多脚本化响应");
            }
            return next;
        });
    }

    private static ChatResponse toolCallResponse(String toolName, String args,
                                                 int prompt, int completion, Integer cacheHit, Integer reasoning) {
        AssistantMessage message = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-" + prompt, "function", toolName, args)))
                .build();
        return response(message, "TOOL_CALLS", prompt, completion, cacheHit, reasoning);
    }

    private static ChatResponse textResponse(String content,
                                             int prompt, int completion, Integer cacheHit, Integer reasoning) {
        return response(AssistantMessage.builder().content(content).build(), "STOP",
                prompt, completion, cacheHit, reasoning);
    }

    private static ChatResponse response(AssistantMessage message, String finishReason,
                                         int prompt, int completion, Integer cacheHit, Integer reasoning) {
        Generation generation = new Generation(message,
                ChatGenerationMetadata.builder().finishReason(finishReason).build());
        OpenAiApi.Usage.PromptTokensDetails promptDetails = cacheHit == null
                ? null : new OpenAiApi.Usage.PromptTokensDetails(null, cacheHit);
        OpenAiApi.Usage.CompletionTokenDetails completionDetails = reasoning == null
                ? null : new OpenAiApi.Usage.CompletionTokenDetails(reasoning, null, null, null);
        // OpenAiApi.Usage 的字段顺序是 completionTokens, promptTokens, totalTokens
        OpenAiApi.Usage nativeUsage = new OpenAiApi.Usage(completion, prompt, prompt + completion,
                promptDetails, completionDetails);
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .id("resp-" + prompt)
                .model("deepseek-chat")
                .usage(new DefaultUsage(prompt, completion, prompt + completion, nativeUsage))
                .build();
        return ChatResponse.builder().generations(List.of(generation)).metadata(metadata).build();
    }

    private static AiResponseMetadata partialOf(Map<String, Object> context) {
        Object value = context.get(AiClient.PARTIAL_USAGE_KEY);
        return value instanceof AiClient.PartialUsage holder ? holder.get() : null;
    }

    private static String lastToolResult(List<Message> messages) {
        Message last = messages.get(messages.size() - 1);
        if (!(last instanceof ToolResponseMessage toolMessage)) {
            return null;
        }
        return toolMessage.getResponses().getFirst().responseData();
    }

    private static String markerOf(String text) {
        if (text == null) {
            return "?";
        }
        int index = text.indexOf("marker=");
        return index < 0 ? "?" : text.substring(index + 7).trim();
    }

    private static double tokens(MeterRegistry registry, String type) {
        Counter counter = registry.find("xiangli.ai.tokens").tag("type", type).counter();
        return counter == null ? 0.0 : counter.count();
    }

    /** 可按 prompt 返回响应的最小 ChatModel；记录所有传入的 Prompt 供断言 */
    private static final class ScriptedChatModel implements ChatModel {

        private final Function<Prompt, ChatResponse> handler;
        private final List<Prompt> prompts = new CopyOnWriteArrayList<>();

        private ScriptedChatModel(Function<Prompt, ChatResponse> handler) {
            this.handler = handler;
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            prompts.add(prompt);
            return handler.apply(prompt);
        }

        List<Prompt> prompts() {
            return prompts;
        }

        @Override
        public ChatOptions getDefaultOptions() {
            return ChatOptions.builder().build();
        }
    }
}
