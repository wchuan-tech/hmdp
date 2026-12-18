package com.xiangli.modules.ai.dto;

/** Provider-reported generation metadata. Values can be absent when the provider omits them. */
public record AiResponseMetadata(Integer promptTokens,
                                 Integer completionTokens,
                                 Integer totalTokens,
                                 String finishReason) {
}
