package com.xiangli.modules.ai;

import com.xiangli.modules.user.entity.User;

import cn.hutool.core.util.StrUtil;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.content.Media;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;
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

    private final AiProperties properties;
    private final ChatClient chatClient;
    private final MeterRegistry meterRegistry;

    public AiClient(AiProperties properties, ObjectProvider<ChatClient.Builder> builderProvider,
                    MeterRegistry meterRegistry) {
        this.properties = properties;
        this.meterRegistry = meterRegistry;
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
        return observe("structured", () -> {
            try {
                org.springframework.ai.chat.client.ResponseEntity<ChatResponse, T> response = chatClient.prompt()
                        .system(system).user(user).call().responseEntity(responseType);
                if (response == null || response.response() == null) {
                    throw new AiException("AI 返回结构化内容为空", "BAD_RESPONSE");
                }
                if (response.entity() == null) {
                    throw new AiException("AI 返回结构化内容为空", "BAD_RESPONSE");
                }
                return new CallResult<>(response.entity(), responseMetadata(response.response()));
            } catch (AiException e) {
                throw e;
            } catch (Exception e) {
                throw new AiException("调用 AI 失败：" + e.getMessage(), "HTTP_ERROR", e);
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
                ChatResponse response = chatClient.prompt()
                        .messages(promptMessages)
                        .call()
                        .chatResponse();
                if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
                    throw new AiException("AI 返回内容为空", "BAD_RESPONSE");
                }
                String content = response.getResult().getOutput().getText();
                if (StrUtil.isBlank(content)) {
                    throw new AiException("AI 返回内容为空", "BAD_RESPONSE");
                }
                return new CallResult<>(content, responseMetadata(response));
            } catch (AiException e) {
                throw e;
            } catch (Exception e) {
                throw new AiException("调用 AI 失败：" + e.getMessage(), "HTTP_ERROR", e);
            }
        });
    }

    /** 从 ChatResponse 取 usage/finishReason，字段缺失时保留 null */
    public static com.xiangli.modules.ai.dto.AiResponseMetadata responseMetadata(ChatResponse response) {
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
        return new com.xiangli.modules.ai.dto.AiResponseMetadata(
                usage == null ? null : usage.getPromptTokens(),
                usage == null ? null : usage.getCompletionTokens(),
                usage == null ? null : usage.getTotalTokens(),
                finishReason);
    }

    /**
     * 带工具的多轮对话，返回最终的 {@link ChatResponse}。
     * <p>
     * 工具执行交给框架（{@code internalToolExecutionEnabled(true)}）：
     * 模型返回 tool_calls 后由 {@code ChatModel} 自己执行、回填、再问，直到给出最终文本。
     * 我们只在 {@code TracedToolCallingManager} 里挂钩记录轨迹与限制次数，
     * 不在业务层再写一遍循环。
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
        ToolCallingChatOptions.Builder optionsBuilder = ToolCallingChatOptions.builder()
                .toolCallbacks(toolCallbacks == null ? List.of() : toolCallbacks)
                .internalToolExecutionEnabled(true)
                .toolContext(toolContext == null ? Map.of() : toolContext);
        if (media != null && !media.isEmpty()) optionsBuilder.model(properties.getVisionModel());
        ToolCallingChatOptions options = optionsBuilder.build();
        return observe("tool_chat", () -> callWithTools(promptMessages, options));
    }

    private ChatResponse callWithTools(List<Message> promptMessages, ToolCallingChatOptions options) {
        try {
            ChatResponse response = chatClient.prompt()
                    .messages(promptMessages)
                    .options(options)
                    .call()
                    .chatResponse();
            if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
                throw new AiException("AI 返回内容为空", "BAD_RESPONSE");
            }
            return response;
        } catch (AiException e) {
            throw e;
        } catch (Exception e) {
            throw new AiException("调用 AI 失败：" + e.getMessage(), "HTTP_ERROR", e);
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
