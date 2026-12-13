package com.xiangli.modules.ai.agent;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.json.JsonExtractor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Plan-And-Execute：先规划、再逐步执行、最后汇总。
 * <p>
 * 三步走：
 * <ol>
 *   <li><b>规划</b>：让模型把问题拆成 2~5 个子任务，输出 {@code {"steps":[...]}}；</li>
 *   <li><b>执行</b>：逐个跑子任务，每一步都能看到前面几步的结果（避免重复查同一件事）；</li>
 *   <li><b>汇总</b>：把所有子结果合成一段自然回答，而不是罗列编号。</li>
 * </ol>
 * 适合「规划一天行程」「对比两家店」「分几步给我建议」这类复合问题；
 * 单次问答走 {@link AgentLoopFlow} 或简单流程就够了。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlanExecuteFlow {

    private static final String SYSTEM_PLAN = """
            把用户的问题拆成 2~5 个可以独立回答的子任务。
            只输出 JSON，不要解释：
            {"steps":["子任务一","子任务二"]}
            要求：
            - 每个子任务一句话，能单独执行；
            - 子任务之间尽量不重复；
            - 不要写"了解需求""分析问题"这类空话。
            """;

    private static final String SYSTEM_STEP = """
            你正在执行一个子任务。只依据给定的背景数据与已完成的结果作答，不要编造。
            输出 1~3 句话，直接给结论，不要重复子任务原文。
            """;

    private static final String SYSTEM_FINAL = """
            把各个子任务的结果综合成一段自然、口语化的回答，直接给用户。
            要求：
            - 不要罗列"子任务1/2/3"；
            - 不要编造数据，信息不足就直说；
            - 提到具体店铺时写全名，前端会渲染成可点击链接。
            """;

    private final AiClient aiClient;
    private final AiProperties properties;
    private final JsonExtractor jsonExtractor;

    /**
     * 执行 Plan-And-Execute。
     *
     * @return 规划失败（模型没按格式输出）时返回 null，由调用方退回简单流程
     */
    public FlowResult run(List<ChatMessage> history, String context) {
        String question = lastUserText(history);
        if (StrUtil.isBlank(question)) {
            return null;
        }
        int maxSteps = Math.max(2, properties.getPlanMaxSteps());
        long deadline = System.currentTimeMillis() + Math.max(8000, properties.getAgentTimeoutMillis());

        // 1) 规划
        StringBuilder planPrompt = new StringBuilder();
        if (StrUtil.isNotBlank(context)) {
            planPrompt.append("【背景】\n").append(context).append("\n");
        }
        planPrompt.append("【用户问题】").append(question);
        String planRaw = aiClient.chat(SYSTEM_PLAN, planPrompt.toString());
        List<String> tasks = parsePlan(planRaw, maxSteps);
        if (tasks.isEmpty()) {
            log.info("规划输出无法解析，退回简单流程: {}", StrUtil.maxLength(planRaw, 120));
            return null;
        }

        List<String> steps = new ArrayList<>();
        steps.add("规划出 " + tasks.size() + " 步：" + String.join("；", tasks));

        // 2) 逐步执行
        StringBuilder done = new StringBuilder();
        List<String> results = new ArrayList<>();
        for (int i = 0; i < tasks.size(); i++) {
            if (System.currentTimeMillis() > deadline) {
                steps.add("达到耗时预算，剩余子任务跳过");
                break;
            }
            String task = tasks.get(i);
            StringBuilder user = new StringBuilder();
            if (StrUtil.isNotBlank(context)) {
                user.append("【背景】\n").append(context).append("\n");
            }
            user.append("【用户原始问题】").append(question).append("\n")
                    .append("【当前子任务】").append(task).append("\n");
            if (done.length() > 0) {
                user.append("【已完成的子任务结果】\n").append(done);
            }
            String result = clean(aiClient.chat(SYSTEM_STEP, user.toString()));
            results.add(result);
            done.append("- ").append(task).append("：").append(result).append("\n");
            steps.add("执行「" + task + "」→ " + oneLine(result));
        }

        if (results.isEmpty()) {
            return null;
        }

        // 3) 汇总
        StringBuilder finalUser = new StringBuilder();
        if (StrUtil.isNotBlank(context)) {
            finalUser.append("【背景】\n").append(context).append("\n");
        }
        finalUser.append("【用户问题】").append(question).append("\n")
                .append("【各子任务结果】\n").append(done);
        String answer = clean(aiClient.chat(SYSTEM_FINAL, finalUser.toString()));
        steps.add("汇总 " + results.size() + " 个子任务结果");
        return new FlowResult(answer, steps, List.of());
    }

    private List<String> parsePlan(String raw, int maxSteps) {
        JsonNode node = jsonExtractor.tryParse(raw);
        if (node == null) {
            return List.of();
        }
        JsonNode steps = node.path("steps");
        List<String> tasks = new ArrayList<>();
        if (steps.isArray()) {
            for (JsonNode step : steps) {
                String text = step.asText("").trim();
                if (!text.isEmpty()) {
                    tasks.add(text);
                }
            }
        }
        if (tasks.size() > maxSteps) {
            tasks = new ArrayList<>(tasks.subList(0, maxSteps));
        }
        return tasks;
    }

    private static String lastUserText(List<ChatMessage> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            if ("user".equals(history.get(i).role())) {
                return history.get(i).content();
            }
        }
        return null;
    }

    private static String oneLine(String text) {
        String flat = StrUtil.blankToDefault(text, "").replaceAll("\\s+", " ").trim();
        return flat.length() > 60 ? flat.substring(0, 60) + "…" : flat;
    }

    private static String clean(String text) {
        return StrUtil.blankToDefault(text, "").trim();
    }
}
