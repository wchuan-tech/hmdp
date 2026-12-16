package com.xiangli.evaluation;

import com.xiangli.modules.ai.context.TokenEstimator;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.ResponseFormat;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.List;

/**
 * 评估专用的 OpenAI 兼容客户端：候选模型与裁判模型各自独立构造，不共用生产 {@code AiClient}。
 * <p>
 * 用 Spring AI 的 {@link OpenAiChatModel} 而不是裸 RestClient：它已经处理了
 * OpenAI 协议、{@code response_format} 与 usage 元数据；每个配置一个实例，base-url / api-key / model 完全隔离。
 */
public class EvalModelClient {

    private final OpenAiChatModel chatModel;
    private final String modelName;
    private final TokenEstimator estimator = new TokenEstimator();

    /**
     * @param responseFormat 非空时所有调用都强制使用该结构化输出（裁判用）；null 表示普通文本（候选用）
     */
    public EvalModelClient(String baseUrl, String apiKey, String modelName, double temperature,
                           long timeoutMs, int maxTokens, ResponseFormat responseFormat) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofMillis(Math.max(1_000L, timeoutMs)));

        String key = (apiKey == null || apiKey.isBlank()) ? "no-key" : apiKey;
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(baseUrl)
                .apiKey(key)
                .restClientBuilder(RestClient.builder().requestFactory(factory))
                .build();

        OpenAiChatOptions.Builder options = OpenAiChatOptions.builder()
                .model(modelName)
                .temperature(temperature)
                .maxTokens(maxTokens);
        if (responseFormat != null) {
            options.responseFormat(responseFormat);
        }

        this.chatModel = OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(options.build())
                .build();
        this.modelName = modelName;
    }

    public String modelName() {
        return modelName;
    }

    /** 单轮调用（system + user），返回文本、token 用量与耗时；空返回按错误处理 */
    public ChatCallResult chat(String system, String user) {
        long start = System.nanoTime();
        ChatResponse response;
        try {
            response = chatModel.call(new Prompt(List.of(new SystemMessage(system), new UserMessage(user))));
        } catch (Exception e) {
            throw new EvalException("模型调用失败(" + modelName + "): " + rootMessage(e), e);
        }
        long latencyMs = (System.nanoTime() - start) / 1_000_000L;

        String text = response == null || response.getResult() == null || response.getResult().getOutput() == null
                ? null : response.getResult().getOutput().getText();
        if (text == null || text.isBlank()) {
            throw new EvalException("模型返回为空(" + modelName + ")");
        }

        Usage usage = response.getMetadata() == null ? null : response.getMetadata().getUsage();
        Integer in = usage == null ? null : usage.getPromptTokens();
        Integer out = usage == null ? null : usage.getCompletionTokens();
        boolean estimated = false;
        if (in == null || in <= 0) {
            in = estimator.estimate(system) + estimator.estimate(user);
            estimated = true;
        }
        if (out == null || out <= 0) {
            out = estimator.estimate(text);
            estimated = true;
        }
        return new ChatCallResult(text.trim(), in, out, estimated, latencyMs);
    }

    /** 预热：首次调用会把模型加载进显存/编译内核（实测可到十几到几十秒）；失败忽略，真正的错误会在用例里记录 */
    public void warmUp() {
        try {
            chat("你是助手，只回复 OK。", "OK");
        } catch (Exception ignored) {
            // 预热失败不阻断：后面的用例会按真实错误记录
        }
    }

    static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) {
            t = t.getCause();
        }
        String msg = t.getMessage();
        return msg == null || msg.isBlank() ? t.getClass().getSimpleName() : msg;
    }
}
