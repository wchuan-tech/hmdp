package com.xiangli.evaluation;

/** 一次模型调用的文本、token 用量与耗时。token 缺失时用估算并打上 estimated 标记。 */
public record ChatCallResult(String text,
                             int inputTokens,
                             int outputTokens,
                             boolean tokensEstimated,
                             long latencyMs) {
}
