package com.xiangli.modules.ai.agent;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.shop.entity.Shop;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 单 Agent 循环（ReAct 风格）。
 * <p>
 * 每一轮让模型二选一：
 * <pre>
 *   {"thought":"为什么做这一步","action":"searchShop","args":{...}}   调用一个工具，结果回填后再问
 *   {"thought":"为什么可以回答了","final":"..."}                      信息够了，给最终回答
 * </pre>
 * 和最初的版本相比，这里补了两件事：
 * <ul>
 *   <li><b>显式 Thought</b>：模型先写一句为什么，再给行动；这句思考会写进过程记录，
 *       下一轮模型看得到自己「刚才在想什么」，轨迹才是连续的；</li>
 *   <li><b>格式纠错</b>：模型跑偏（非 JSON、action 缺失、final 为空、重复查同一件事）时，
 *       不再把错误输出直接当回答，而是回填一条纠正指令让它重来，有次数上限。</li>
 * </ul>
 * 用「让模型输出 JSON」而不是原生 function calling，原因：
 * <ul>
 *   <li>换模型（DeepSeek / 通义 / 本地 vLLM）不需要改工具注册方式；</li>
 *   <li>解析失败可以退化成「把原文当回答」，不会直接报错；</li>
 *   <li>整条链路可测试——给定工具返回，断言下一步动作。</li>
 * </ul>
 * 三道保险：最大步数、总耗时预算、模型不按格式输出时直接收尾。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentLoopFlow {

    /** thought 只是给人看的一句理由，太长会挤占上下文 */
    private static final int MAX_THOUGHT_CHARS = 200;

    private static final String SYSTEM_AGENT = """
            你是「巷里」的探店助手，可以调用工具查询本地店铺数据。
            每次只输出一个 JSON 对象，不要输出 Markdown 代码块，不要输出任何解释性文字。
            两种格式二选一：
            1) 需要查数据：{"thought":"为什么查这个","action":"工具名","args":{...}}
            2) 信息够了：  {"thought":"为什么可以回答了","final":"给用户的回答"}
            规则：
            - 先写 thought 说明为什么做这一步，再给 action 或 final。
            - 一次只调用一个工具；拿到结果后再决定下一步。
            - 不要用相同参数重复调用同一个工具；信息够了就直接 final。
            - 最多调用 %d 次工具，超过就必须给 final。
            - 只能使用工具返回的数据，严禁编造店名、评分、地址、营业时间。
            - final 里提到具体店铺时写全名，前端会把它渲染成可点击链接。
            可用工具：
            %s
            """;

    private final AiClient aiClient;
    private final AiToolBox toolBox;
    private final AiProperties properties;
    private final AgentJson agentJson;

    /**
     * 跑一轮 Agent 循环。
     *
     * @param history 已清洗的对话历史（最后一条是用户问题）
     * @param context 背景信息（当前店铺 / 预检索结果）
     */
    public FlowResult run(List<ChatMessage> history, String context) {
        int maxSteps = Math.max(1, properties.getAgentMaxSteps());
        int maxRetries = Math.max(0, properties.getAgentMaxRetries());
        // 预算取配置值：配 1 秒就真的按 1 秒收尾，不再强行抬到 5 秒
        long budget = properties.getAgentTimeoutMillis() > 0 ? properties.getAgentTimeoutMillis() : 25000L;
        long deadline = System.currentTimeMillis() + budget;

        List<String> steps = new ArrayList<>();
        List<Shop> touched = new ArrayList<>();
        StringBuilder trace = new StringBuilder();
        String lastSignature = null;
        String lastObservation = null;
        int retries = 0;

        for (int round = 0; round < maxSteps; round++) {
            if (System.currentTimeMillis() > deadline) {
                steps.add("达到耗时预算，提前收尾");
                break;
            }

            String raw = callModel(history, context, trace, maxSteps);
            JsonNode node = agentJson.tryParse(raw);
            String reason;

            if (node == null) {
                reason = "不是合法 JSON";
            } else {
                String thought = thought(node);
                String action = StrUtil.trimToNull(node.path("action").asText(null));
                String finalText = node.path("final").asText(null);

                if (action != null) {
                    if (StrUtil.isNotBlank(finalText)) {
                        log.warn("模型同时返回 action 与 final，按 action 处理：{}", action);
                    }
                    String signature = action + "|" + node.path("args");
                    if (signature.equals(lastSignature)) {
                        reason = "重复调用：" + action + " 参数与上次相同";
                    } else {
                        AiToolBox.ToolResult result = toolBox.call(action, node.path("args"));
                        lastSignature = signature;
                        lastObservation = result.observation();
                        touched.addAll(result.shops());

                        boolean effective = toolSucceeded(result.observation());
                        steps.add("第 " + (round + 1) + " 轮：调用 " + action + describeArgs(node.path("args"))
                                + thoughtSuffix(thought) + " → "
                                + (effective ? oneLine(result.observation())
                                             : "工具调用未生效：" + oneLine(result.observation())));
                        trace.append("\n【第 ").append(round + 1).append(" 次工具调用：").append(action)
                                .append(thought.isEmpty() ? "" : "，思考：" + thought).append("】\n")
                                .append(result.observation()).append("\n");
                        continue;
                    }
                } else if (StrUtil.isNotBlank(finalText)) {
                    steps.add("第 " + (round + 1) + " 轮：模型给出最终回答" + thoughtSuffix(thought));
                    return new FlowResult(finalText.trim(), steps, touched);
                } else {
                    reason = finalText == null ? "JSON 里既没有 action 也没有 final" : "final 内容为空";
                }
            }

            // 走到这里说明这一轮的输出不能直接当回答：能纠正就回填指令重来，不能就按原文兜底
            if (retries >= maxRetries) {
                steps.add("格式纠正失败（" + retries + " 次），按原文兜底");
                return new FlowResult(fallbackReply(raw, lastObservation), steps, touched);
            }
            retries++;
            appendCorrection(trace, reason);
            steps.add("第 " + (round + 1) + " 轮：格式错误（" + reason + "），回填纠正（"
                    + retries + "/" + maxRetries + "）");
        }

        // 步数或时间用尽：让模型基于已有观察直接总结，不再允许调工具
        String text = aiClient.chatMessages(buildPayload(history, context, trace,
                "已达工具调用上限，请基于以上结果直接给出最终回答，不要再要求调用工具。"));
        String reply = StrUtil.isBlank(text) ? firstLine(lastObservation) : text.trim();
        steps.add("达到步数上限，强制汇总");
        return new FlowResult(StrUtil.blankToDefault(reply, "抱歉，我暂时没能答上来，换个问法再试试？"), steps, touched);
    }

    private String callModel(List<ChatMessage> history, String context,
                             StringBuilder trace, int maxSteps) {
        String system = String.format(SYSTEM_AGENT, maxSteps, toolBox.describe());
        List<Map<String, String>> payload = new ArrayList<>();
        payload.add(Map.of("role", "system", "content", system));
        for (ChatMessage message : history) {
            payload.add(Map.of("role", message.role(), "content", message.content()));
        }
        StringBuilder user = new StringBuilder();
        if (StrUtil.isNotBlank(context)) {
            user.append("【背景】\n").append(context).append("\n");
        }
        if (trace.length() > 0) {
            user.append("【过程记录】").append(trace)
                    .append("\n请继续：要么再调用一个工具，要么输出 final。\n");
        }
        if (user.length() > 0) {
            payload.add(Map.of("role", "user", "content", user.toString()));
        }
        return aiClient.chatMessages(payload);
    }

    private List<Map<String, String>> buildPayload(List<ChatMessage> history, String context,
                                                   StringBuilder trace, String instruction) {
        List<Map<String, String>> payload = new ArrayList<>();
        payload.add(Map.of("role", "system", "content", String.format(
                "你是「巷里」的探店助手。请基于给定的工具查询结果回答用户，不要编造数据。")));
        for (ChatMessage message : history) {
            payload.add(Map.of("role", message.role(), "content", message.content()));
        }
        StringBuilder user = new StringBuilder();
        if (StrUtil.isNotBlank(context)) {
            user.append("【背景】\n").append(context).append("\n");
        }
        user.append("【工具查询结果】").append(trace).append("\n").append(instruction);
        payload.add(Map.of("role", "user", "content", user.toString()));
        return payload;
    }

    /** 把纠正指令写进过程记录：下一轮模型能看到自己错在哪、正确格式是什么 */
    private void appendCorrection(StringBuilder trace, String reason) {
        trace.append("\n【格式纠正】上一次输出不是约定格式：").append(reason)
                .append("。请只输出一个 JSON 对象：\n")
                .append("{\"thought\":\"...\",\"action\":\"工具名\",\"args\":{...}} 或 ")
                .append("{\"thought\":\"...\",\"final\":\"回答\"}。\n")
                .append("可用工具：\n").append(toolBox.describe()).append("\n");
    }

    /** 取 thought，缺省为空串；超长截断，避免一句理由挤占上下文 */
    private static String thought(JsonNode node) {
        String text = StrUtil.blankToDefault(node.path("thought").asText(""), "").trim();
        return StrUtil.maxLength(text, MAX_THOUGHT_CHARS);
    }

    private static String thoughtSuffix(String thought) {
        return thought.isEmpty() ? "" : "（思考：" + thought + "）";
    }

    /** 工具层自己消化掉的错误（未知工具/缺参数/执行异常），不算格式错误，按普通观察回填 */
    private static boolean toolSucceeded(String observation) {
        if (observation == null) {
            return false;
        }
        return !(observation.startsWith("未知工具")
                || observation.startsWith("缺少参数")
                || (observation.startsWith("工具 ") && observation.contains("执行失败")));
    }

    private static String fallbackReply(String raw, String lastObservation) {
        String text = clean(raw);
        if (StrUtil.isNotBlank(text)) {
            return text;
        }
        return StrUtil.blankToDefault(firstLine(lastObservation), "抱歉，我暂时没能答上来，换个问法再试试？");
    }

    private static String firstLine(String text) {
        if (StrUtil.isBlank(text)) {
            return null;
        }
        for (String line : text.split("\\R")) {
            if (StrUtil.isNotBlank(line)) {
                return oneLine(line.trim());
            }
        }
        return null;
    }

    private static String describeArgs(JsonNode args) {
        if (args == null || args.isNull() || args.isEmpty()) {
            return "";
        }
        return "(" + args.toString() + ")";
    }

    private static String oneLine(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() > 80 ? flat.substring(0, 80) + "…" : flat;
    }

    private static String clean(String text) {
        return text == null ? "" : text.trim();
    }
}
