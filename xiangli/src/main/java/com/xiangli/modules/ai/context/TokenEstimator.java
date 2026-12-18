package com.xiangli.modules.ai.context;

import com.xiangli.modules.ai.dto.ChatMessage;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 偏高的保守估算，宁可少放一轮，也尽量避免真实超窗。ASCII 每四字符一个 token，
 * CJK 等非 ASCII 每个码点一个，另计每条消息的封装开销。
 * OpenAI Cookbook 提醒消息格式、模型和工具定义都会造成估算与实际计费差异；
 * 这里不是硬保证。接入精确 tokenizer 时只需替换本类实现。
 */
@Component
public class TokenEstimator {
    public int estimate(String text) {
        if (text == null) return 0;
        int ascii = 0;
        int other = 0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            if (cp < 128) ascii++;
            else other++;
            i += Character.charCount(cp);
        }
        return other + (ascii + 3) / 4;
    }

    public int estimate(List<ChatMessage> messages) {
        return messages.stream().mapToInt(message -> 4 + estimate(message.content())).sum();
    }
}
