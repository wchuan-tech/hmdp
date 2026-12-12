package com.xiangli.modules.ai.dto;

import java.util.List;

/**
 * 对话回复。
 *
 * @param reply    助手回复
 * @param fallback 是否走了兜底（没配 Key / 调用失败）
 * @param sources  本次回答参考的店铺名（后端按问题检索出来的，可能为空）
 * @param links    可点击跳转的实体，由后端按真实记录生成，前端渲染成链接
 * @param route    实际走的分流路径：SIMPLE / AGENT / PLAN_EXECUTE
 * @param steps    执行轨迹（简单问答为空；Agent / Plan 会带工具调用与子任务）
 */
public record ChatReply(String reply,
                        boolean fallback,
                        List<String> sources,
                        List<ChatLink> links,
                        String route,
                        List<String> steps) {

    /** 兼容旧调用方：不关心路由时默认按「简单回答」处理 */
    public ChatReply(String reply, boolean fallback, List<String> sources, List<ChatLink> links) {
        this(reply, fallback, sources, links, "SIMPLE", List.of());
    }
}
