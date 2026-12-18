package com.xiangli.modules.ai;

import com.xiangli.modules.user.entity.User;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.ai.agent.ModelCapabilities;
import com.xiangli.modules.ai.dto.AiResponseMetadata;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.ResponseFormat;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 大模型客户端（Spring AI 版）。
 * <p>
 * 用 Spring AI 的 {@link ChatClient} 替换了手写的 RestClient 调用，
 * 底层仍然走 OpenAI 兼容协议（application.yaml 里指向 DeepSeek）。
 * <p>
 * 对外的方法签名与旧版一致（{@link #chat} / {@link #chatMessages}），
 * 所以 {@code AiServiceImpl} 一行都不用改——这也是当初把调用封装在这一层的价值。
 * <p>
 * 用 {@link ObjectProvider} 拿 ChatClient.Builder：没配 Key 时容器里可能没有可用的
 * ChatModel，这里允许它为空，调用时再抛 {@code NO_MODEL}，由上层降级。
 */
@Component
public class AiClient {

    /**
     * 预算兜底（TOOL_LIMIT/TOOL_TIMEOUT）时，把已经发生的主调用累计用量放回 ToolContext 的 key。
     * 正常完成时直接由最终 ChatResponse 携带，不需要读这个 key。
     * <p>
     * 值是 {@link PartialUsage} 可变 Holder：{@code OpenAiChatOptions} 构建时会复制 ToolContext 的条目，
     * 直接放不可变 metadata 会回传不到调用方。
     */
    public static final String PARTIAL_USAGE_KEY = "aiPartialUsage";

    /** 预算兜底用量的可变 Holder；AiClient 每轮更新，AgentLoopFlow 从自己的 ToolContext 读取最新值 */
    public static final class PartialUsage {

        private volatile AiResponseMetadata metadata;

        public PartialUsage() {
        }

        /** 供测试或调用方预置用量；正常链路由 AiClient 每轮调用 {@code set} 更新 */
        public PartialUsage(AiResponseMetadata metadata) {
            this.metadata = metadata;
        }

        public AiResponseMetadata get() {
            return metadata;
        }

        void set(AiResponseMetadata metadata) {
            this.metadata = metadata;
        }
    }

    private final AiProperties properties;
    private final ChatClient chatClient;
    private final MeterRegistry meterRegistry;
    private final ToolCallingManager toolCallingManager;

    public AiClient(AiProperties properties, ObjectProvider<ChatClient.Builder> builderProvider,
                    MeterRegistry meterRegistry, ToolCallingManager toolCallingManager) {
        this.properties = properties;
        this.meterRegistry = meterRegistry;
        this.toolCallingManager = toolCallingManager;
        ChatClient.Builder builder = builderProvider.getIfAvailable();
        this.chatClient = builder == null ? null : builder.build();
    }

    /**
     * 单轮对话：给系统提示词 + 一条用户输入。
     */
    public String chat(String system, String user) {
        return chatMessages(List.of(
                Map.of("role", "system", "content", system),
                Map.of("role", "user", "content", user)));
    }

    /** 带 token 元数据的模型调用结果，供护栏/重写把用量并入现有 metadata */
    public record CallResult<T>(T content, com.xiangli.modules.ai.dto.AiResponseMetadata metadata) {
    }

    /** One-shot structured response converted by Spring AI's output converter. */
    public <T> T chatStructured(String system, String user, Class<T> responseType) {
        return chatStructuredWithMeta(system, user, responseType).content();
    }

    /**
     * 与 {@link #chatStructured} 相同（仍走 {@code .entity(Class)} 的结构化输出），
     * 额外把 provider 返回的 usage 一并带回，用于护栏成本统计。
     */
    public <T> CallResult<T> chatStructuredWithMeta(String system, String user, Class<T> responseType) {
        requireUsable();
        ModelCapabilities capabilities = ModelCapabilities.resolve(properties);
        boolean jsonObjectMode = properties.getCapabilities().isJsonObjectMode();
        if (jsonObjectMode && !capabilities.supportsJsonOutput()) {
            throw new AiException("当前模型不支持 JSON Output 模式（" + properties.getModel() + "）",
                    AiErrorCodes.CAPABILITY_JSON_UNSUPPORTED);
        }
        return observe("structured", () -> {
            try {
                OpenAiChatOptions.Builder options = OpenAiChatOptions.builder().model(properties.getModel());
                applyStructuredThinking(options, capabilities);
                String systemPrompt = system;
                if (jsonObjectMode) {
                    // DeepSeek 只支持 json_object；且要求 system/user prompt 里出现 json 字样
                    options.responseFormat(ResponseFormat.builder()
                            .type(ResponseFormat.Type.JSON_OBJECT).build());
                    systemPrompt = ensureJsonInstruction(system, user);
                }
                org.springframework.ai.chat.client.ResponseEntity<ChatResponse, T> response = chatClient.prompt()
                        .system(systemPrompt).user(user).options(options.build()).call().responseEntity(responseType);
                if (response == null || response.response() == null) {
                    throw new AiException("AI 返回结构化内容为空", "BAD_RESPONSE");
                }
                if (response.entity() == null) {
                    throw new AiException("AI 返回结构化内容为空", "BAD_RESPONSE");
                }
                recordUsage(response.response());
                return new CallResult<>(response.entity(), responseMetadata(response.response()));
            } catch (AiException e) {
                throw e;
            } catch (Exception e) {
                throw aiFailure(e);
            }
        });
    }

    /**
     * 多轮对话：调用方自己拼好完整 messages（含 system）。
     */
    public String chatMessages(List<Map<String, String>> messages) {
        return chatMessagesWithMeta(messages).content();
    }

    /** 与 {@link #chatMessages} 相同，额外返回 usage（护栏重写用） */
    public CallResult<String> chatMessagesWithMeta(List<Map<String, String>> messages) {
        requireUsable();
        List<Message> promptMessages = messages.stream().map(this::toMessage).toList();
        return observe("chat", () -> {
            try {
                ModelCapabilities capabilities = ModelCapabilities.resolve(properties);
                OpenAiChatOptions.Builder optionsBuilder = OpenAiChatOptions.builder().model(properties.getModel());
                applyStructuredThinking(optionsBuilder, capabilities);
                OpenAiChatOptions options = optionsBuilder.build();
                ChatResponse response = chatClient.prompt()
                        .messages(promptMessages)
                        .options(options)
                        .call()
                        .chatResponse();
                if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
                    throw new AiException("AI 返回内容为空", "BAD_RESPONSE");
                }
                String content = response.getResult().getOutput().getText();
                if (StrUtil.isBlank(content)) {
                    throw new AiException("AI 返回内容为空", "BAD_RESPONSE");
                }
                recordUsage(response);
                return new CallResult<>(content, responseMetadata(response));
            } catch (AiException e) {
                throw e;
            } catch (Exception e) {
                throw aiFailure(e);
            }
        });
    }

    /** 结构化/重写调用在思考模型上也默认关闭思考：护栏有 2s 预算，思考会明显增加延迟和 token */
    private void applyStructuredThinking(OpenAiChatOptions.Builder options, ModelCapabilities capabilities) {
        if (capabilities.supportsReasoning() && properties.getCapabilities().isDisableThinkingForStructured()) {
            options.extraBody(Map.of("thinking", Map.of("type", "disabled")));
        }
    }

    /** 从 ChatResponse 取 usage/finishReason 及 DeepSeek 缓存/推理 token；字段缺失时保留 null */
    public static AiResponseMetadata responseMetadata(ChatResponse response) {
        if (response == null) {
            return null;
        }
        var usage = response.getMetadata() == null ? null : response.getMetadata().getUsage();
        var generation = response.getResult();
        String finishReason = generation == null || generation.getMetadata() == null
                ? null : generation.getMetadata().getFinishReason();
        if (usage == null && finishReason == null) {
            return null;
        }
        Integer cacheHit = null;
        Integer cacheMiss = null;
        Integer reasoning = null;
        Object nativeUsage = usage == null ? null : usage.getNativeUsage();
        if (nativeUsage instanceof OpenAiApi.Usage openAiUsage) {
            if (openAiUsage.promptTokensDetails() != null) {
                cacheHit = openAiUsage.promptTokensDetails().cachedTokens();
            }
            if (cacheHit != null && openAiUsage.promptTokens() != null) {
                cacheMiss = Math.max(0, openAiUsage.promptTokens() - cacheHit);
            }
            if (openAiUsage.completionTokenDetails() != null) {
                reasoning = openAiUsage.completionTokenDetails().reasoningTokens();
            }
        }
        return new AiResponseMetadata(
                usage == null ? null : usage.getPromptTokens(),
                usage == null ? null : usage.getCompletionTokens(),
                usage == null ? null : usage.getTotalTokens(),
                finishReason, cacheHit, cacheMiss, reasoning);
    }

    /**
     * 带工具的多轮对话，返回最终的 {@link ChatResponse}。
     * <p>
     * 工具循环由本类自己驱动（{@code internalToolExecutionEnabled(false)}）：
     * 每轮模型响应先保留 native usage，再交给 {@code ToolCallingManager} 执行工具、回填消息、进入下一轮，
     * 直到模型不再请求工具。这样做的原因：Spring AI 1.1.8 内置循环用
     * {@code UsageCalculator.getCumulativeUsage} 累加多次调用 usage 时会生成普通 {@code DefaultUsage}，
     * 从第二次调用起丢掉 DeepSeek 的 {@code prompt_tokens_details.cached_tokens} 与
     * {@code completion_tokens_details.reasoning_tokens}。
     * <p>
     * 轨迹记录、工具次数上限/终止指令、耗时预算仍由 {@code TracedToolCallingManager} 在执行工具时处理；
     * 这里只负责循环与逐轮 usage 聚合。最终返回的 {@link ChatResponse} 的 usage 是「主调用所有轮次」的累计值，
     * 并仍以 {@link OpenAiApi.Usage} 作为 native usage，因此 {@link #responseMetadata(ChatResponse)} 能读出全部成本字段。
     * <p>
     * 不把 ChatClient 暴露给业务层：模型调用的超时、异常包装统一在这一层处理。
     *
     * @param messages       完整消息（含 system）
     * @param toolCallbacks  可调用的工具
     * @param toolContext    传给工具侧的信箱（店铺收集器、执行轨迹）
     */
    public ChatResponse chatWithTools(List<Map<String, String>> messages,
                                      List<ToolCallback> toolCallbacks,
                                      Map<String, Object> toolContext) {
        return chatWithTools(messages, toolCallbacks, toolContext, List.of());
    }

    public ChatResponse chatWithTools(List<Map<String, String>> messages,
                                      List<ToolCallback> toolCallbacks,
                                      Map<String, Object> toolContext, List<Media> media) {
        requireUsable();
        if (media != null && !media.isEmpty() && StrUtil.isBlank(properties.getVisionModel())) {
            throw new AiException("图片理解尚未配置视觉模型（xiangli.ai.vision-model）", "VISION_NOT_CONFIGURED");
        }
        boolean vision = media != null && !media.isEmpty();
        String effectiveModel = vision ? properties.getVisionModel() : properties.getModel();
        ModelCapabilities capabilities = ModelCapabilities.resolve(properties, effectiveModel);
        if (!capabilities.supportsTools()) {
            throw new AiException("当前模型不支持工具调用（" + effectiveModel + "）",
                    AiErrorCodes.CAPABILITY_TOOLS_UNSUPPORTED);
        }

        List<Message> promptMessages = new java.util.ArrayList<>(messages.stream().map(this::toMessage).toList());
        if (media != null && !media.isEmpty()) {
            int lastUser = -1;
            for (int i = promptMessages.size() - 1; i >= 0; i--) {
                if (promptMessages.get(i) instanceof UserMessage) { lastUser = i; break; }
            }
            if (lastUser < 0) throw new AiException("图片必须附加到用户消息", "BAD_REQUEST");
            UserMessage text = (UserMessage) promptMessages.get(lastUser);
            promptMessages.set(lastUser, UserMessage.builder().text(text.getText()).media(media).build());
        }
        PartialUsage partialUsage = new PartialUsage();
        if (toolContext != null) {
            try {
                // 在 options 构建前放进调用方传入的 Map；OpenAiChatOptions 会复制条目，但值仍是同一个 Holder 引用
                toolContext.put(PARTIAL_USAGE_KEY, partialUsage);
            } catch (UnsupportedOperationException e) {
                // 调用方传了不可变 Map：不影响主流程，只是预算兜底时拿不到部分用量
            }
        }
        OpenAiChatOptions.Builder optionsBuilder = OpenAiChatOptions.builder()
                .model(effectiveModel)
                .toolCallbacks(toolCallbacks == null ? List.of() : toolCallbacks)
                .internalToolExecutionEnabled(false)
                .toolContext(toolContext == null ? Map.of() : toolContext);
        if (capabilities.supportsReasoning() && properties.getCapabilities().isDisableThinkingWithTools()) {
            // 当前文档：带 tools 时必须回传历史 reasoning_content；Spring AI 1.1.8 不回传。
            // 因此能力矩阵标记 supportsTools 的思考模型在工具请求里显式关闭思考，避免 400。
            optionsBuilder.extraBody(Map.of("thinking", Map.of("type", "disabled")));
        }
        OpenAiChatOptions options = optionsBuilder.build();
        return observe("tool_chat", () -> callWithTools(promptMessages, options, partialUsage, effectiveModel));
    }

    private ChatResponse callWithTools(List<Message> promptMessages, OpenAiChatOptions options,
                                       PartialUsage partialUsage, String effectiveModel) {
        List<Message> history = new java.util.ArrayList<>(promptMessages);
        UsageAccumulator usage = new UsageAccumulator();
        // 与 TracedToolCallingManager 的软上限相容：每个工具轮次最多 maxToolCalls 次，再加终止轮与最终回答轮。
        // 没有 trace 的调用没有 manager 限额，这里兜一层，避免模型无限要工具。
        int maxRounds = Math.max(1, properties.getAgentMaxSteps()) + 2;
        try {
            for (int round = 1; ; round++) {
                if (round > maxRounds) {
                    throw new AiException("工具调用轮次超过上限", "TOOL_LIMIT");
                }
                ChatResponse response = chatClient.prompt()
                        .messages(history)
                        .options(options)
                        .call()
                        .chatResponse();
                if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
                    throw new AiException("AI 返回内容为空", "BAD_RESPONSE");
                }
                // 每轮模型调用完成后立刻记账：即使后面工具超限/超时，已经发生的调用也计入指标与兜底 metadata
                recordUsage(response, effectiveModel);
                usage.add(response);
                if (partialUsage != null) {
                    partialUsage.set(usage.toMetadata());
                }
                if (!response.hasToolCalls()) {
                    return usage.attachTo(response);
                }
                ToolExecutionResult execution = toolCallingManager.executeToolCalls(
                        new Prompt(history, options), response);
                if (execution.returnDirect()) {
                    ChatResponse direct = ChatResponse.builder()
                            .from(response)
                            .generations(ToolExecutionResult.buildGenerations(execution))
                            .build();
                    return usage.attachTo(direct);
                }
                history = new java.util.ArrayList<>(execution.conversationHistory());
            }
        } catch (AiException e) {
            throw e;
        } catch (Exception e) {
            throw aiFailure(e);
        }
    }

    /** 把累计 usage 写回最终响应；保留最后一次响应的 generations/finishReason 与其他 metadata */
    private static ChatResponse withUsage(ChatResponse response, Usage usage) {
        ChatResponseMetadata metadata = response.getMetadata();
        ChatResponseMetadata.Builder builder = ChatResponseMetadata.builder().usage(usage);
        if (metadata != null) {
            builder.id(metadata.getId()).model(metadata.getModel());
            if (metadata.getRateLimit() != null) {
                builder.rateLimit(metadata.getRateLimit());
            }
            if (metadata.getPromptMetadata() != null) {
                builder.promptMetadata(metadata.getPromptMetadata());
            }
            metadata.entrySet().forEach(entry -> builder.keyValue(entry.getKey(), entry.getValue()));
        }
        return ChatResponse.builder().from(response).metadata(builder.build()).build();
    }

    /**
     * 主调用多轮 usage 聚合器。
     * <p>
     * prompt/completion/total 逐轮相加，保持框架原来的「一次请求累计所有模型轮次」语义；
     * 缓存命中/未命中与 reasoning 只有「所有产生了 usage 的轮次都返回了该字段」时才给累计值，
     * 任一轮缺失就保持 null——不把部分轮次的值当成本次请求的完整账单。
     */
    private static final class UsageAccumulator {

        private boolean sawUsage;
        private int promptTokens;
        private int completionTokens;
        private int totalTokens;
        private boolean cacheHitKnown = true;
        private int cacheHitTokens;
        private boolean reasoningKnown = true;
        private int reasoningTokens;
        private String lastFinishReason;

        void add(ChatResponse response) {
            AiResponseMetadata metadata = responseMetadata(response);
            if (metadata == null) {
                return;
            }
            lastFinishReason = metadata.finishReason();
            if (metadata.totalTokens() == null || metadata.totalTokens() == 0) {
                // 该轮没有可观测 usage：缓存/推理字段不能当作已知的 0
                cacheHitKnown = false;
                reasoningKnown = false;
                return;
            }
            sawUsage = true;
            promptTokens += metadata.promptTokens() == null ? 0 : metadata.promptTokens();
            completionTokens += metadata.completionTokens() == null ? 0 : metadata.completionTokens();
            totalTokens += metadata.totalTokens();
            if (metadata.promptTokens() == null || metadata.promptCacheHitTokens() == null) {
                cacheHitKnown = false;
            } else {
                cacheHitTokens += metadata.promptCacheHitTokens();
            }
            if (metadata.reasoningTokens() == null) {
                reasoningKnown = false;
            } else {
                reasoningTokens += metadata.reasoningTokens();
            }
        }

        AiResponseMetadata toMetadata() {
            if (!sawUsage) {
                return null;
            }
            Integer cacheHit = cacheHitKnown ? cacheHitTokens : null;
            Integer cacheMiss = cacheHit == null ? null : Math.max(0, promptTokens - cacheHit);
            return new AiResponseMetadata(promptTokens, completionTokens, totalTokens, lastFinishReason,
                    cacheHit, cacheMiss, reasoningKnown ? reasoningTokens : null);
        }

        ChatResponse attachTo(ChatResponse response) {
            if (!sawUsage) {
                return response;
            }
            OpenAiApi.Usage.PromptTokensDetails promptDetails = cacheHitKnown
                    ? new OpenAiApi.Usage.PromptTokensDetails(null, cacheHitTokens) : null;
            OpenAiApi.Usage.CompletionTokenDetails completionDetails = reasoningKnown
                    ? new OpenAiApi.Usage.CompletionTokenDetails(reasoningTokens, null, null, null) : null;
            // OpenAiApi.Usage 的字段顺序是 completionTokens, promptTokens, totalTokens
            OpenAiApi.Usage nativeUsage = new OpenAiApi.Usage(completionTokens, promptTokens, totalTokens,
                    promptDetails, completionDetails);
            return withUsage(response,
                    new DefaultUsage(promptTokens, completionTokens, totalTokens, nativeUsage));
        }
    }

    private <T> T observe(String operation, Supplier<T> invocation) {
        Timer.Sample sample = Timer.start(meterRegistry);
        String outcome = "success";
        try {
            return invocation.get();
        } catch (RuntimeException e) {
            outcome = "error";
            throw e;
        } finally {
            sample.stop(Timer.builder("xiangli.ai.model.duration")
                    .description("AI model call duration")
                    .tag("operation", operation).tag("outcome", outcome).register(meterRegistry));
            Counter.builder("xiangli.ai.model.requests")
                    .description("AI model requests")
                    .tag("operation", operation).tag("outcome", outcome).register(meterRegistry).increment();
        }
    }

    /** 记录本次模型调用的 token 指标（DeepSeek 返回的缓存命中/未命中与推理 token） */
    private void recordUsage(ChatResponse response) {
        recordUsage(response, properties.getModel());
    }

    private void recordUsage(ChatResponse response, String model) {
        recordUsage(responseMetadata(response), model);
    }

    private void recordUsage(AiResponseMetadata metadata) {
        recordUsage(metadata, properties.getModel());
    }

    private void recordUsage(AiResponseMetadata metadata, String model) {
        if (metadata == null) {
            return;
        }
        incrementTokens("prompt", metadata.promptTokens(), model);
        incrementTokens("completion", metadata.completionTokens(), model);
        incrementTokens("prompt_cache_hit", metadata.promptCacheHitTokens(), model);
        incrementTokens("prompt_cache_miss", metadata.promptCacheMissTokens(), model);
        incrementTokens("reasoning", metadata.reasoningTokens(), model);
    }

    private void incrementTokens(String type, Integer tokens, String model) {
        if (tokens == null) {
            return;
        }
        Counter.builder("xiangli.ai.tokens")
                .description("AI token usage")
                .tag("type", type)
                .tag("model", model)
                .register(meterRegistry)
                .increment(tokens);
    }

    /** 把底层 HTTP/Spring AI 异常映射为带明确 code 的 AiException（错误码分层见 AiErrorCodes） */
    private AiException aiFailure(Exception e) {
        if (e instanceof AiException ai) {
            return ai;
        }
        Integer status = AiErrorCodes.statusOf(e);
        String code = status == null ? "HTTP_ERROR" : AiErrorCodes.codeForStatus(status);
        return new AiException("调用 AI 失败：" + e.getMessage(), code, e);
    }

    /** DeepSeek JSON Output 要求 system/user prompt 里出现 json 字样；缺失时补一句 */
    private static String ensureJsonInstruction(String system, String user) {
        String combined = (system == null ? "" : system) + "\n" + (user == null ? "" : user);
        if (combined.toLowerCase(Locale.ROOT).contains("json")) {
            return system;
        }
        return (system == null ? "" : system) + "\n输出必须是合法的 json 对象。";
    }

    private void requireUsable() {
        if (!properties.usable()) {
            throw new AiException("未配置 AI Key（xiangli.ai.api-key / DEEPSEEK_API_KEY）", "MISSING_KEY");
        }
        if (chatClient == null) {
            throw new AiException("容器里没有可用的 ChatModel，检查 spring.ai.openai.* 配置", "NO_MODEL");
        }
    }

    private Message toMessage(Map<String, String> message) {
        String role = message.getOrDefault("role", "user");
        String content = message.getOrDefault("content", "");
        return switch (role) {
            case "system" -> new SystemMessage(content);
            case "assistant" -> new AssistantMessage(content);
            default -> new UserMessage(content);
        };
    }
}
