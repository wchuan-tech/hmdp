package com.xiangli.modules.ai.memory;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.ChatMessage;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 服务端会话记忆。
 * <p>
 * 解决的问题：现在前端每次把完整历史回放上来，服务端没有会话概念——
 * 刷新页面、换设备历史就没了，而且客户端能随意篡改历史。
 * 开启后由服务端持有会话，前端只传 {@code conversationId} 和最新一句话。
 * <p>
 * 三个约定：
 * <ul>
 *   <li>只存「一问一答」，中间轮次（工具调用、格式纠正、plan 子任务）不落库；</li>
 *   <li>写入前做与 {@code AiServiceImpl.sanitize()} 相同的清洗，防止超长内容撑爆内存；</li>
 *   <li>窗口由 {@link MessageWindowChatMemory} 截断，存储由注入的
 *       {@link ChatMemoryRepository} 决定——换 Redis 只需换 bean。</li>
 * </ul>
 */
@Component
public class AiChatMemory {

    /** 与 AiServiceImpl.sanitize 保持一致：单条内容最多 500 字 */
    private static final int MAX_CONTENT_CHARS = 500;

    private final ChatMemory chatMemory;
    private final int maxMessages;

    public AiChatMemory(ChatMemoryRepository repository, AiProperties properties) {
        this.maxMessages = Math.max(2, properties.getMemory().getMaxMessages());
        this.chatMemory = MessageWindowChatMemory.builder()
                .chatMemoryRepository(repository)
                .maxMessages(maxMessages)
                .build();
    }

    /**
     * 记录一轮问答。
     * <p>
     * 只在模型真正回答成功后调用：失败/降级时不写，避免留下半句话污染下一轮上下文。
     */
    public void addTurn(String conversationId, String userText, String answer) {
        if (StrUtil.isBlank(conversationId)) {
            return;
        }
        String user = clean(userText);
        String assistant = clean(answer);
        if (user == null && assistant == null) {
            return;
        }
        List<Message> turn = new ArrayList<>(2);
        if (user != null) {
            turn.add(new UserMessage(user));
        }
        if (assistant != null) {
            turn.add(new AssistantMessage(assistant));
        }
        chatMemory.add(conversationId, turn);
    }

    /** 读取历史；只返回 user / assistant 两种角色，其他类型一律丢弃 */
    public List<ChatMessage> history(String conversationId) {
        if (StrUtil.isBlank(conversationId)) {
            return List.of();
        }
        List<Message> messages = chatMemory.get(conversationId);
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        List<ChatMessage> result = new ArrayList<>(messages.size());
        for (Message message : messages) {
            MessageType type = message.getMessageType();
            String text = clean(message.getText());
            if (text == null) {
                continue;
            }
            if (type == MessageType.USER) {
                result.add(new ChatMessage("user", text));
            } else if (type == MessageType.ASSISTANT) {
                result.add(new ChatMessage("assistant", text));
            }
        }
        return result;
    }

    public void clear(String conversationId) {
        if (StrUtil.isNotBlank(conversationId)) {
            chatMemory.clear(conversationId);
        }
    }

    public int maxMessages() {
        return maxMessages;
    }

    /** 去空白 + 截断；空串返回 null，表示这条不存 */
    private static String clean(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return StrUtil.maxLength(trimmed, MAX_CONTENT_CHARS);
    }
}
