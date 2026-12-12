package com.xiangli.modules.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 解析规划输出的 JSON（只有 Plan-And-Execute 在用）。
 * <p>
 * 模型经常在 JSON 外面包一层 ```json 或加一段“好的，我来…”，
 * 所以这里只做一件事：从左花括号起截到匹配的右花括号为止，再交给 Jackson。
 * 解析失败返回 null，调用方据此走“把原文当回答”的兜底。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlanJson {

    private final ObjectMapper objectMapper;

    /** 提取并解析 JSON；失败返回 null */
    public JsonNode tryParse(String text) {
        String json = extract(text);
        if (json == null) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            log.debug("模型输出不是合法 JSON: {}", e.getMessage());
            return null;
        }
    }

    /** 截取第一个 { 到与之配对的 } */
    public static String extract(String text) {
        if (text == null) {
            return null;
        }
        int start = text.indexOf('{');
        if (start < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escape = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escape) {
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return text.substring(start, i + 1);
                }
            }
        }
        return null;
    }
}
