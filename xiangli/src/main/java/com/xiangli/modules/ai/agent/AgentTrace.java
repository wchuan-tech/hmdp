package com.xiangli.modules.ai.agent;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.shop.entity.Shop;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次 Agent 对话的执行轨迹（请求级）。
 * <p>
 * 框架接管工具循环后，中间过程发生在 {@code ChatModel} 内部，业务层看不到每一轮，
 * 所以轨迹由 {@link TracedToolCallingManager} 在每次工具执行时写入这里，
 * 再由 {@link AgentLoopFlow} 取出来组装 {@code FlowResult}。
 * <p>
 * 这个对象随 {@code ToolContext} 传递，**每个请求一个**：
 * 放在单例字段里会在并发下串数据，是必须避免的写法。
 */
public class AgentTrace {

    /** 放进 ToolContext 的 key */
    public static final String KEY = "agentTrace";

    private static final int ONE_LINE_LIMIT = 80;

    /** 工具调用次数上限（软上限，见 TracedToolCallingManager 的终止指令） */
    private final int maxToolCalls;

    /** 软预算截止时间 */
    private final long deadline;

    private final List<String> steps = new ArrayList<>();

    /** 命中的店铺；工具通过 ToolContext 往里塞，用于生成可点击链接 */
    private final List<Shop> shops = new ArrayList<>();

    private int toolCalls;

    /** 已注入终止指令的轮数，最多 1 轮 */
    private int terminalRounds;

    private String lastObservation;

    /** 本轮所有工具返回的原始文本，供输出护栏核对事实（不只保留最后一条） */
    private final List<String> observations = new ArrayList<>();

    public AgentTrace(int maxToolCalls, long deadline) {
        this.maxToolCalls = Math.max(1, maxToolCalls);
        this.deadline = deadline;
    }

    /** 记录一次工具执行；文案沿用改造前的「第 N 次工具调用：…」风格 */
    public synchronized void record(String name, String args, String observation) {
        toolCalls++;
        lastObservation = observation;
        if (observation != null) {
            observations.add(observation);
        }
        steps.add("第 " + toolCalls + " 次工具调用：" + name + describeArgs(args) + " → " + oneLine(observation));
    }

    /** 本轮全部 tool observation（每轮工具返回的原文，供护栏核对） */
    public synchronized List<String> observations() {
        return new ArrayList<>(observations);
    }

    /** 距离软预算截止还有多少毫秒（护栏/重写不能越过这个预算） */
    public synchronized long remainingMillis() {
        return Math.max(0L, deadline - System.currentTimeMillis());
    }

    /**
     * 由 observation 拼出的简短事实摘要：护栏重写仍不通过时的确定性兜底。
     * 不调用模型、不引入任何 observation 之外的信息。
     */
    public synchronized String factSummary() {
        List<String> lines = new ArrayList<>();
        for (String observation : observations) {
            if (StrUtil.isBlank(observation)) {
                continue;
            }
            for (String raw : observation.split("\\R")) {
                String line = raw.trim();
                if (line.isEmpty()) {
                    continue;
                }
                String shortened = line.length() > 120 ? line.substring(0, 120) + "…" : line;
                if (!lines.contains(shortened)) {
                    lines.add(shortened);
                }
                if (lines.size() >= 6) {
                    break;
                }
            }
            if (lines.size() >= 6) {
                break;
            }
        }
        if (lines.isEmpty()) {
            return "暂时没有查到可用的数据。";
        }
        String body = String.join("\n", lines);
        if (body.length() > 300) {
            body = body.substring(0, 300) + "…";
        }
        return "根据已查到的数据：\n" + body;
    }

    /** 最终回答那一步，让 steps 的语义仍然是「用户可感知的步数」 */
    public synchronized void addFinalStep() {
        steps.add("模型给出最终回答");
    }

    /** 追加一条说明（例如「工具预算耗尽，用已查数据兜底」） */
    public synchronized void addNote(String note) {
        steps.add(note);
    }

    /**
     * 工具预算耗尽时的兜底回答。
     * <p>
     * 关键点：**已经查到的数据不能丢**。上限/超时不是「没查到」，
     * 而是「查到了但没来得及让模型总结」，所以把最后一条工具结果直接交给用户，
     * 并说明原因；店铺链接仍由 shops 生成。
     */
    public synchronized String partialAnswer(String reason) {
        String observation = lastObservationLine();
        if (StrUtil.isBlank(observation)) {
            return "这次没能查完（" + reason + "），换个更具体的问题再试试？";
        }
        return "已经查到一些信息，但" + reason + "，先给你目前的结果：\n" + observation;
    }

    /** 已执行的工具调用次数（上层据此把 route 标成 AGENT / SIMPLE） */
    public synchronized int toolCalls() {
        return toolCalls;
    }

    public synchronized boolean overLimit() {
        return toolCalls >= maxToolCalls;
    }

    public synchronized boolean expired() {
        return System.currentTimeMillis() > deadline;
    }

    public synchronized int terminalRounds() {
        return terminalRounds;
    }

    public synchronized void enterTerminalRound() {
        terminalRounds++;
    }

    public synchronized List<String> steps() {
        return new ArrayList<>(steps);
    }

    /** 直接返回内部列表：工具会往里 add，这里不拷贝 */
    public List<Shop> shops() {
        return shops;
    }

    /** 最后一轮工具结果的首行，模型答空时用它兜底 */
    public synchronized String lastObservationLine() {
        if (StrUtil.isBlank(lastObservation)) {
            return null;
        }
        for (String line : lastObservation.split("\\R")) {
            if (StrUtil.isNotBlank(line)) {
                return oneLine(line.trim());
            }
        }
        return null;
    }

    private static String describeArgs(String args) {
        return StrUtil.isBlank(args) || "{}".equals(args.trim()) ? "" : "(" + oneLine(args) + ")";
    }

    private static String oneLine(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() > ONE_LINE_LIMIT ? flat.substring(0, ONE_LINE_LIMIT) + "…" : flat;
    }
}
