package com.xiangli.modules.ai.controller;

import com.xiangli.modules.content.entity.Blog;
import com.xiangli.modules.shop.entity.Shop;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.embedding.ShopVectorIndexer;
import com.xiangli.modules.ai.dto.BlogDraftRequest;
import com.xiangli.modules.ai.dto.ChatRequest;
import com.xiangli.common.context.UserHolder;
import com.xiangli.common.result.Result;
import com.xiangli.modules.ai.service.IAiService;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 能力接口。
 * <p>
 * 四个场景：
 * <ul>
 *   <li>{@code POST /ai/chat}：右下角助手小窗的多轮对话；</li>
 *   <li>{@code POST /ai/blog/draft}：写笔记时按店铺信息生成草稿；</li>
 *   <li>{@code GET  /ai/shop/{id}/summary}：把店铺评价汇总成优点/槽点；</li>
 *   <li>{@code GET  /ai/status}：前端据此显示「在线 / 演示模式」。</li>
 * </ul>
 * 前三个都不会因为「没配 Key / 模型超时」而失败，而是返回带 {@code fallback=true}
 * 的兜底结果——AI 是增强项，不能成为页面的单点故障。
 */
@RestController
@RequestMapping("/ai")
public class AiController {

    @Resource
    private IAiService aiService;

    @Resource
    private AiProperties aiProperties;

    @Resource
    private ShopVectorIndexer shopVectorIndexer;

    /**
     * 助手对话。
     * <p>
     * 前端每次带上完整历史（后端只取最近 10 条），并可选带上当前店铺 id。
     */
    @PostMapping("/chat")
    public Result chat(@Valid @RequestBody(required = false) ChatRequest request) {
        ChatRequest req = request == null ? new ChatRequest(List.of(), null, null, null) : request;
        return Result.ok(aiService.chat(req.messages(), req.shopId(), req.mode(), req.conversationId()));
    }

    /**
     * 清空某个会话的服务端记忆。
     * <p>
     * 走现有鉴权：/ai/** 在白名单里，所以这里手动校验登录态，
     * 未登录直接返回 401（与 LoginInterceptor 的行为一致）。
     */
    @DeleteMapping("/chat/{conversationId}")
    public Result clearConversation(@PathVariable("conversationId") String conversationId,
                                    HttpServletResponse response) {
        if (UserHolder.getUser() == null) {
            response.setStatus(401);
            return Result.fail("请先登录");
        }
        if (!conversationId.matches("[A-Za-z0-9_-]{1,64}")) {
            return Result.fail("会话 id 格式错误");
        }
        aiService.clearConversation(conversationId);
        return Result.ok();
    }
    /**
     * 重建向量索引（增量）。
     * <p>
     * 不在启动时自动全量嵌入：会拖慢启动、烧 token。这里显式触发，
     * 鉴权沿用 sync-token 的做法——配了 {@code xiangli.ai.reindex-token} 就必须带
     * {@code X-Reindex-Token} 请求头。
     *
     * @param limit 本次最多处理多少家店（受配置上限约束）
     */
    @PostMapping("/admin/reindex")
    public Result reindex(@RequestHeader(value = "X-Reindex-Token", required = false) String token,
                          @RequestParam(value = "limit", defaultValue = "200") int limit) {
        if (StrUtil.isNotBlank(aiProperties.getReindexToken())
                && !aiProperties.getReindexToken().equals(token)) {
            return Result.fail("token 不匹配");
        }
        return Result.ok(shopVectorIndexer.reindex(limit));
    }
    /** 生成探店笔记草稿 */
    @PostMapping("/blog/draft")
    public Result draftBlog(@Valid @RequestBody(required = false) BlogDraftRequest request) {
        BlogDraftRequest req = request == null ? new BlogDraftRequest(null, null, null) : request;
        return Result.ok(aiService.draftBlog(req.shopId(), req.keywords(), req.style()));
    }

    /**
     * 店铺评价摘要
     *
     * @param refresh 传 true 跳过缓存重新生成
     */
    @GetMapping("/shop/{id}/summary")
    public Result shopSummary(@PathVariable("id") Long id,
                              @RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        return Result.ok(aiService.summarizeShop(id, refresh));
    }

    /** 给前端用的状态：只暴露是否在线和模型名，绝不返回 Key */
    @GetMapping("/status")
    public Result status() {
        Map<String, Object> data = new LinkedHashMap<>(4);
        data.put("mode", aiService.liveMode() ? "live" : "demo");
        data.put("model", aiProperties.getModel());
        return Result.ok(data);
    }
}
