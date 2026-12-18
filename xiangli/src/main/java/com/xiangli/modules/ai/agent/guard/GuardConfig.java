package com.xiangli.modules.ai.agent.guard;

import lombok.Data;

/** 输出护栏配置：护栏只做补充校验，替代不了舱壁/超时/工具次数上限。 */
@Data
public class GuardConfig {
    /** 是否启用输出护栏（仅在 toolCalls>0 时触发） */
    private boolean enabled = true;
    /** 单次护栏校验调用的超时（毫秒），同时不能超过 Agent 的剩余预算 */
    private int timeoutMillis = 2000;
}
