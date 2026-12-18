package com.xiangli.modules.ai.agent.guard;

import java.util.List;

/**
 * 输出护栏的结构化判定结果（由模型经 {@code .entity(GuardVerdict.class)} 产出）。
 *
 * @param valid           回答中的事实是否全部能在可用数据中找到依据
 * @param issues          未通过时的问题列表（简短中文），用于重写时作为系统消息回填
 * @param correctedAnswer 修正后的回答建议（不直接返回给用户）
 */
public record GuardVerdict(boolean valid, List<String> issues, String correctedAnswer) {
}
