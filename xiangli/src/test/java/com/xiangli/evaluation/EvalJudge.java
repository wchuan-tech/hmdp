package com.xiangli.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiangli.modules.shop.entity.Shop;
import org.springframework.ai.openai.api.ResponseFormat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * LLM-as-a-Judge 裁判：独立模型、temperature=0.0、强制结构化输出（JSON Schema / ResponseFormat）。
 */
public class EvalJudge {

    public static final String FORMAT_JSON_SCHEMA = "json_schema";
    public static final String FORMAT_JSON_OBJECT = "json_object";

    /** 裁判输出 schema：faithfulness / relevance 为 1-5 的整数，reason 为短句 */
    static final Map<String, Object> JUDGE_SCHEMA = buildSchema();

    private final EvalModelClient client;
    private final ObjectMapper mapper = new ObjectMapper();

    public EvalJudge(EvalConfig.Judge config) {
        this.client = new EvalModelClient(config.getBaseUrl(), config.getApiKey(), config.getModel(),
                config.getTemperature(), config.getTimeoutMs(), config.getMaxTokens(),
                buildResponseFormat(config.getResponseFormat()));
    }

    /**
     * 让裁判模型对「候选回答」打分。
     * <p>
     * 输出不符合 schema（缺字段/越界/不是 JSON）时抛 {@link EvalException}，
     * 由 runner 记录该用例的 judge 阶段失败，不中断其他用例。
     */
    public JudgeResult judge(EvalCase evalCase, List<Shop> shops, String candidateAnswer) {
        ChatCallResult call = client.chat(EvalPrompts.judgeSystem(),
                EvalPrompts.judgeUser(evalCase, shops, candidateAnswer));

        JsonNode root;
        try {
            root = mapper.readTree(extractJson(call.text()));
        } catch (EvalException e) {
            throw e;
        } catch (Exception e) {
            throw new EvalException("裁判输出不是合法 JSON: " + abbreviate(call.text()), e);
        }
        if (root == null || !root.isObject()) {
            throw new EvalException("裁判输出不是 JSON 对象: " + abbreviate(call.text()));
        }

        int faithfulness = score(root, "faithfulness");
        int relevance = score(root, "relevance");
        JsonNode reasonNode = root.get("reason");
        if (reasonNode == null || !reasonNode.isTextual() || reasonNode.asText().isBlank()) {
            throw new EvalException("裁判输出缺少 reason 字段或为空");
        }
        String reason = reasonNode.asText().trim();
        if (reason.length() > 200) {
            reason = reason.substring(0, 200) + "…";
        }
        return new JudgeResult(faithfulness, relevance, reason,
                call.inputTokens(), call.outputTokens(), call.tokensEstimated(), call.latencyMs());
    }

    /** 预热裁判模型（不影响评分结果） */
    public void warmUp() {
        client.warmUp();
    }

    static ResponseFormat buildResponseFormat(String format) {
        if (format == null || format.isBlank() || FORMAT_JSON_SCHEMA.equalsIgnoreCase(format.trim())) {
            return ResponseFormat.builder()
                    .type(ResponseFormat.Type.JSON_SCHEMA)
                    .jsonSchema(ResponseFormat.JsonSchema.builder()
                            .name("judge_result")
                            .strict(true)
                            .schema(JUDGE_SCHEMA)
                            .build())
                    .build();
        }
        if (FORMAT_JSON_OBJECT.equalsIgnoreCase(format.trim())) {
            return ResponseFormat.builder()
                    .type(ResponseFormat.Type.JSON_OBJECT)
                    .build();
        }
        throw new IllegalArgumentException("不支持的裁判输出格式: " + format + "（仅支持 json_schema / json_object）");
    }

    private static Map<String, Object> buildSchema() {
        Map<String, Object> faithfulness = new LinkedHashMap<>();
        faithfulness.put("type", "integer");
        faithfulness.put("minimum", 1);
        faithfulness.put("maximum", 5);
        faithfulness.put("description", "回答中的事实在检索资料中的可支撑程度，5=完全有依据，1=大量编造");

        Map<String, Object> relevance = new LinkedHashMap<>();
        relevance.put("type", "integer");
        relevance.put("minimum", 1);
        relevance.put("maximum", 5);
        relevance.put("description", "回答是否切题并覆盖参考答案要点，5=完全切题准确，1=离题");

        Map<String, Object> reason = new LinkedHashMap<>();
        reason.put("type", "string");
        reason.put("maxLength", 200);
        reason.put("description", "一句话扣分原因，无扣分写「无明显问题」");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("faithfulness", faithfulness);
        properties.put("relevance", relevance);
        properties.put("reason", reason);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("faithfulness", "relevance", "reason"));
        schema.put("additionalProperties", false);
        return schema;
    }

    private static int score(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new EvalException("裁判输出字段 " + field + " 缺失或不是整数");
        }
        int value = node.asInt();
        if (value < 1 || value > 5) {
            throw new EvalException("裁判输出字段 " + field + " 超出 1-5 范围: " + value);
        }
        return value;
    }

    /** 容忍模型偶尔夹带 Markdown 代码块：截取第一个 { 到最后一个 } */
    static String extractJson(String text) {
        if (text == null) {
            throw new EvalException("裁判输出为空");
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new EvalException("裁判输出里找不到 JSON 对象: " + abbreviate(text));
        }
        return text.substring(start, end + 1);
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() > 200 ? flat.substring(0, 200) + "…" : flat;
    }

    /** 裁判打分结果 + 该次调用的 token/耗时 */
    public record JudgeResult(int faithfulness, int relevance, String reason,
                              int inputTokens, int outputTokens, boolean tokensEstimated,
                              long latencyMs) {
    }
}
