package com.xiangli.modules.ai.dto;

/**
 * Provider-reported generation metadata.
 * <p>
 * 前 4 个字段保持原有语义；后 3 个为可选的 DeepSeek 成本字段：
 * 缓存命中/未命中 token（来自 usage.prompt_tokens_details.cached_tokens 推导）与推理 token
 * （usage.completion_tokens_details.reasoning_tokens）。拿不到时保持 null，不编造。
 */
public record AiResponseMetadata(Integer promptTokens,
                                 Integer completionTokens,
                                 Integer totalTokens,
                                 String finishReason,
                                 Integer promptCacheHitTokens,
                                 Integer promptCacheMissTokens,
                                 Integer reasoningTokens) {

    /** 兼容旧调用方 */
    public AiResponseMetadata(Integer promptTokens, Integer completionTokens, Integer totalTokens,
                              String finishReason) {
        this(promptTokens, completionTokens, totalTokens, finishReason, null, null, null);
    }
}
