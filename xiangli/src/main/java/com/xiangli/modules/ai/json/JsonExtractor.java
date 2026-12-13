package com.xiangli.modules.ai.json;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 从模型输出里抠 JSON 的公共工具。
 * <p>
 * 之前有两份实现：{@code AiServiceImpl.extractJson}（取首尾大括号）和
 * {@code PlanJson.extract}（逐个字符配平、能正确处理字符串里的括号与转义）。
 * 这里统一保留后者——前者遇到正文里带 {@code }} 的句子会截歪。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JsonExtractor {

    private final ObjectMapper objectMapper;

    /** 提取并解析第一个 JSON 对象；失败返回 null */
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

    /** 截取第一个 { 到与之配对的 }，跳过字符串内的括号与转义 */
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

    /** 读 JSON 数组里的非空字符串，用于 pros / cons */
    public List<String> readStringArray(JsonNode node) {
        List<String> list = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(item -> {
                String text = item.asText("").trim();
                if (!text.isEmpty()) {
                    list.add(text);
                }
            });
        }
        return list;
    }
}
