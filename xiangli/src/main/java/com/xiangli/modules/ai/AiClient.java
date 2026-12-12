package com.xiangli.modules.ai;

import com.xiangli.modules.user.entity.User;

import cn.hutool.core.util.StrUtil;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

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

    public AiClient(AiProperties properties, ObjectProvider<ChatClient.Builder> builderProvider) {
        this.properties = properties;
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

    /**
     * 多轮对话：调用方自己拼好完整 messages（含 system）。
     */
    public String chatMessages(List<Map<String, String>> messages) {
        if (!properties.usable()) {
            throw new AiException("未配置 AI Key（xiangli.ai.api-key / DEEPSEEK_API_KEY）", "MISSING_KEY");
        }
        if (chatClient == null) {
            throw new AiException("容器里没有可用的 ChatModel，检查 spring.ai.openai.* 配置", "NO_MODEL");
        }

        List<Message> promptMessages = messages.stream().map(this::toMessage).toList();
        try {
            String content = chatClient.prompt()
                    .messages(promptMessages)
                    .call()
                    .content();
            if (StrUtil.isBlank(content)) {
                throw new AiException("AI 返回内容为空", "BAD_RESPONSE");
            }
            return content;
        } catch (AiException e) {
            throw e;
        } catch (Exception e) {
            throw new AiException("调用 AI 失败：" + e.getMessage(), "HTTP_ERROR", e);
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
