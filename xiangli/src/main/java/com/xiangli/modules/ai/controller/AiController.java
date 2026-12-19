package com.xiangli.modules.ai.controller;

import com.xiangli.modules.content.entity.Blog;
import com.xiangli.modules.shop.entity.Shop;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.agent.AiToolBox;
import com.xiangli.modules.ai.agent.AiToolRegistry;
import com.xiangli.modules.ai.agent.action.AiActionToolBox;
import com.xiangli.modules.ai.agent.action.PendingAction;
import com.xiangli.modules.ai.agent.action.PendingActionService;
import com.xiangli.modules.ai.embedding.ShopVectorIndexer;
import com.xiangli.modules.ai.dto.BlogDraftRequest;
import com.xiangli.modules.ai.dto.ChatRequest;
import com.xiangli.common.context.UserHolder;
import com.xiangli.common.result.Result;
import com.xiangli.modules.ai.service.IAiService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.ArrayList;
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
@Slf4j
@RestController
@RequestMapping("/ai")
public class AiController {

    @Resource
    private IAiService aiService;

    @Resource
    private AiProperties aiProperties;

    @Resource
    private ShopVectorIndexer shopVectorIndexer;

    @Resource
    private PendingActionService pendingActionService;

    @Resource
    private AiToolRegistry aiToolRegistry;

    /**
     * 助手对话。
     * <p>
     * 入口只限制请求条数。历史按模型预算裁剪，当前店铺可选。
     */
    @PostMapping("/chat")
    public Result chat(@Valid @RequestBody(required = false) ChatRequest request) {
        ChatRequest req = request == null ? new ChatRequest(List.of(), null, null, null, List.of()) : request;
        return aiService.chat(req);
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

    /**
     * 查询待确认动作详情（只读，仅发起人可见）。
     * <p>
     * 返回原样的工具名与参数，供确认弹窗展示；不会执行任何工具。
     * pending 时 data.status=pending；处理中/已处理/已失败/已取消/过期通过 success=false + 明确文案区分。
     */
    @GetMapping("/actions/{id}")
    public Result actionDetail(@PathVariable("id") String id, HttpServletResponse response) {
        Long userId = requireUserId(response);
        if (userId == null) {
            return Result.fail("请先登录");
        }
        if (!validActionId(id)) {
            return Result.fail("动作 id 格式错误");
        }
        PendingActionService.ActionResult view;
        try {
            view = pendingActionService.view(id, userId);
        } catch (RuntimeException e) {
            log.warn("查询待确认动作失败：actionId={}, error={}", id, e.getClass().getSimpleName());
            return Result.fail("系统繁忙，请稍后重试");
        }
        if (!view.success()) {
            return Result.fail(view.message());
        }
        PendingAction action = view.action();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actionId", action.id());
        data.put("toolName", action.toolName());
        data.put("args", action.args());
        data.put("createdAt", action.createdAt());
        data.put("expiresAt", action.expiresAt());
        data.put("status", view.status() == null ? "pending" : view.status());
        return Result.ok(data);
    }

    /**
     * 确认并执行一个待确认动作。仅发起人可确认；claim 原子领取保证最多进入执行一次；
     * 执行成功写 executed，执行异常写 failed（不自动重试）；agent 没有自动确认工具。
     */
    @PostMapping("/actions/{id}/confirm")
    public Result confirmAction(@PathVariable("id") String id, HttpServletResponse response) {
        Long userId = requireUserId(response);
        if (userId == null) {
            return Result.fail("请先登录");
        }
        if (!validActionId(id)) {
            return Result.fail("动作 id 格式错误");
        }
        PendingActionService.ActionResult claimed;
        try {
            claimed = pendingActionService.claim(id, userId);
        } catch (RuntimeException e) {
            log.warn("领取待确认动作失败：actionId={}, error={}", id, e.getClass().getSimpleName());
            return Result.fail("系统繁忙，请稍后重试");
        }
        if (!claimed.success()) {
            return Result.fail(claimed.message());
        }
        PendingAction action = claimed.action();
        Map<String, Object> toolContext = new LinkedHashMap<>();
        toolContext.put(AiActionToolBox.USER_ID_KEY, userId);
        if (action.conversationId() != null) {
            toolContext.put(AiActionToolBox.CONVERSATION_ID_KEY, action.conversationId());
        }
        toolContext.put(AiToolBox.SHOPS_KEY, new ArrayList<>());
        try {
            String result = aiToolRegistry.executeConfirmed(action.toolName(), action.args(), toolContext);
            PendingActionService.ActionResult finalized;
            try {
                finalized = pendingActionService.markExecuted(id, action);
            } catch (RuntimeException e) {
                log.warn("待确认动作状态写回失败：actionId={}, tool={}, error={}",
                        id, action.toolName(), e.getClass().getSimpleName());
                finalized = null;
            }
            if (finalized == null || !finalized.success()) {
                pendingActionService.audit(userId, action, "执行成功但状态记录失败");
                log.warn("待确认动作已执行但状态写回失败：actionId={}, tool={}", id, action.toolName());
                return Result.fail("操作已执行，但状态记录失败，请勿重复操作");
            }
            pendingActionService.audit(userId, action, result);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("actionId", action.id());
            data.put("toolName", action.toolName());
            data.put("args", action.args());
            data.put("result", result);
            data.put("status", "executed");
            return Result.ok(data);
        } catch (Exception e) {
            String reason = shortReason(e);
            try {
                pendingActionService.markFailed(id, action, reason);
            } catch (RuntimeException markError) {
                log.warn("待确认动作失败状态写回失败：actionId={}, tool={}, error={}",
                        id, action.toolName(), markError.getClass().getSimpleName());
            }
            pendingActionService.audit(userId, action, "执行失败：" + reason);
            log.warn("AI 待确认动作执行失败：actionId={}, tool={}, error={}",
                    action.id(), action.toolName(), e.getClass().getSimpleName());
            return Result.fail("操作执行失败，请重新发起新动作");
        }
    }

    /** 取消一个待确认动作；仅 pending 阶段可取消，取消后不能确认，重复操作返回明确失败原因 */
    @PostMapping("/actions/{id}/cancel")
    public Result cancelAction(@PathVariable("id") String id, HttpServletResponse response) {
        Long userId = requireUserId(response);
        if (userId == null) {
            return Result.fail("请先登录");
        }
        if (!validActionId(id)) {
            return Result.fail("动作 id 格式错误");
        }
        PendingActionService.ActionResult cancelled;
        try {
            cancelled = pendingActionService.cancel(id, userId);
        } catch (RuntimeException e) {
            log.warn("取消待确认动作失败：actionId={}, error={}", id, e.getClass().getSimpleName());
            return Result.fail("系统繁忙，请稍后重试");
        }
        if (!cancelled.success()) {
            return Result.fail(cancelled.message());
        }
        PendingAction action = cancelled.action();
        pendingActionService.audit(userId, action, "cancelled");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actionId", action.id());
        data.put("toolName", action.toolName());
        data.put("args", action.args());
        data.put("status", "cancelled");
        return Result.ok(data);
    }

    /** 失败原因只保留类名 + 截断后的消息，避免把完整参数/长响应写进状态与日志 */
    private static String shortReason(Exception e) {
        String message = e.getMessage() == null ? "" : e.getMessage().replaceAll("\\s+", " ").trim();
        if (message.length() > 160) {
            message = message.substring(0, 160);
        }
        return e.getClass().getSimpleName() + (message.isEmpty() ? "" : "：" + message);
    }

    private static Long requireUserId(HttpServletResponse response) {
        var user = UserHolder.getUser();
        if (user == null || user.getId() == null) {
            response.setStatus(401);
            return null;
        }
        return user.getId();
    }

    private static boolean validActionId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,64}");
    }
}
