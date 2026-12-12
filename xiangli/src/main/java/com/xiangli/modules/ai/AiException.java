package com.xiangli.modules.ai;

/**
 * AI 调用失败。
 * <p>
 * 单独区分出来，是为了让业务层能明确判断「是模型调用挂了」还是「业务逻辑有问题」：
 * 前者可以静默降级成兜底文案，后者应该暴露出来。
 */
public class AiException extends RuntimeException {

    /** 上游错误码，例如 MISSING_KEY / HTTP_401 / BAD_RESPONSE */
    private final String code;

    public AiException(String message, String code) {
        super(message);
        this.code = code;
    }

    public AiException(String message, String code, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
