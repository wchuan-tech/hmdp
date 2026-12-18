package com.xiangli.modules.ai.agent;

import org.springframework.ai.tool.execution.ToolCallResultConverter;

import java.lang.reflect.Type;

/**
 * 工具结果原样返回。
 * <p>
 * Spring AI 默认用 Jackson 把返回值序列化成 JSON，字符串会被加上一层引号
 * （{@code "查到 2 家店"}），模型看到的和用户看到的都多了一对引号。
 * 我们的工具本来就返回「给模型读的纯文本」，所以这里直接透传。
 * @author WChuan
 */
public class PlainTextToolResultConverter implements ToolCallResultConverter {

    @Override
    public String convert(Object result, Type returnType) {
        if (result == null) {
            return "";
        }
        return String.valueOf(result);
    }
}
