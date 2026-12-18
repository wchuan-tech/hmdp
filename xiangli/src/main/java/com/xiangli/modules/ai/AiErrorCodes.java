package com.xiangli.modules.ai;

import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import java.net.SocketTimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DeepSeek API 错误码分层（核对日期 2026-12-18）。
 * <p>
 * 400/401/402/422（以及 413）属于配置或请求错误，不重试；
 * 408/429/5xx 可降级/可重试。现有 {@code AiException} 的 code 统一为
 * {@code HTTP_400/401/402/408/413/422/429/5XX}，未知保持 {@code HTTP_ERROR}。
 */
public final class AiErrorCodes {

    public static final String CAPABILITY_TOOLS_UNSUPPORTED = "CAPABILITY_TOOLS_UNSUPPORTED";
    public static final String CAPABILITY_JSON_UNSUPPORTED = "CAPABILITY_JSON_UNSUPPORTED";

    private AiErrorCodes() {
    }

    public static String codeForStatus(int status) {
        return switch (status) {
            case 400 -> "HTTP_400";
            case 401 -> "HTTP_401";
            case 402 -> "HTTP_402";
            case 408 -> "HTTP_408";
            case 413 -> "HTTP_413";
            case 422 -> "HTTP_422";
            case 429 -> "HTTP_429";
            default -> status >= 500 && status <= 599 ? "HTTP_5XX" : "HTTP_ERROR";
        };
    }

    public static boolean isRetryable(String code) {
        return "HTTP_408".equals(code) || "HTTP_429".equals(code) || "HTTP_5XX".equals(code);
    }

    public static boolean isConfigurationOrRequest(String code) {
        return "HTTP_400".equals(code) || "HTTP_401".equals(code) || "HTTP_402".equals(code)
                || "HTTP_413".equals(code) || "HTTP_422".equals(code);
    }

    private static final Pattern HTTP_MESSAGE = Pattern.compile("HTTP\\s+(\\d{3})\\b");

    /** 从异常链里提取上游 HTTP 状态码；取不到返回 null */
    public static Integer statusOf(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof RestClientResponseException responseException) {
                return responseException.getStatusCode().value();
            }
            if (current instanceof ResponseStatusException statusException) {
                return statusException.getStatusCode().value();
            }
            if (current instanceof NonTransientAiException || current instanceof TransientAiException) {
                Integer parsed = parseStatus(current.getMessage());
                if (parsed != null) {
                    return parsed;
                }
            }
            if (current instanceof ResourceAccessException || current instanceof SocketTimeoutException) {
                return 408;
            }
            current = current.getCause();
        }
        return null;
    }

    /** Spring AI 的重试包装异常只把上游状态写在 message 前缀，例如 "HTTP 401 - ..." */
    private static Integer parseStatus(String message) {
        if (message == null) {
            return null;
        }
        Matcher matcher = HTTP_MESSAGE.matcher(message);
        if (matcher.find()) {
            int status = Integer.parseInt(matcher.group(1));
            return status >= 400 && status <= 599 ? status : null;
        }
        return null;
    }
}
