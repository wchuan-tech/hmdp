package com.xiangli.modules.ai.agent.action;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiangli.modules.ai.AiProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 待确认动作的 Redis 存储与状态机。
 * <p>
 * 状态：{@code pending → claimed（执行中，短租约）→ executed / failed}；取消为 {@code cancelled}。
 * <ul>
 *   <li>pending 键保存原始动作，TTL = {@code pending-ttl-seconds}（默认 300s）；</li>
 *   <li>领取时用 Lua 原子删除 pending，写 claim（执行中，TTL = {@code claim-lease-seconds}，默认 60s）
 *       与 started（历史标记，TTL = {@code done-ttl-seconds}，默认 86400s）；</li>
 *   <li>执行成功/失败后写 done（独立 TTL = {@code done-ttl-seconds}）并删除 claim/started；
 *       失败只写 failed，不自动重试；租约过期但未 finalize 时，started 仍在，确认返回“状态未知”，
 *       禁止静默重领写操作；</li>
 *   <li>取消只在 pending 阶段允许，原子写 done=cancelled；</li>
 *   <li>他人、过期、已处理、已取消、处理中、状态未知均返回明确原因且不改变状态；</li>
 *   <li>Redis 读写异常统一转为 ActionResult 失败“系统繁忙，请稍后重试”，并只记录 actionId/tool/userId。</li>
 * </ul>
 */
@Slf4j
@Component
public class PendingActionService {

    static final String PENDING_PREFIX = "xiangli:ai:action:";
    static final String CLAIM_PREFIX = "xiangli:ai:action:claim:";
    static final String STARTED_PREFIX = "xiangli:ai:action:started:";
    static final String DONE_PREFIX = "xiangli:ai:action:done:";

    static final String UNAVAILABLE_MESSAGE = "系统繁忙，请稍后重试";

    private static final DefaultRedisScript<Long> CLAIM_SCRIPT = new DefaultRedisScript<>(
            "local current = redis.call('GET', KEYS[1]); "
                    + "if not current then return 0 end; "
                    + "if current ~= ARGV[1] then return 0 end; "
                    + "if redis.call('EXISTS', KEYS[2]) == 1 or redis.call('EXISTS', KEYS[3]) == 1 "
                    + "or redis.call('EXISTS', KEYS[4]) == 1 then return 0 end; "
                    + "redis.call('DEL', KEYS[1]); "
                    + "redis.call('SET', KEYS[2], ARGV[2], 'EX', ARGV[3]); "
                    + "redis.call('SET', KEYS[3], ARGV[2], 'EX', ARGV[4]); "
                    + "return 1", Long.class);

    private static final DefaultRedisScript<Long> CANCEL_SCRIPT = new DefaultRedisScript<>(
            "local current = redis.call('GET', KEYS[1]); "
                    + "if not current then return 0 end; "
                    + "if current ~= ARGV[1] then return 0 end; "
                    + "if redis.call('EXISTS', KEYS[2]) == 1 or redis.call('EXISTS', KEYS[3]) == 1 "
                    + "or redis.call('EXISTS', KEYS[4]) == 1 then return 0 end; "
                    + "redis.call('DEL', KEYS[1]); "
                    + "redis.call('SET', KEYS[4], ARGV[2], 'EX', ARGV[3]); "
                    + "return 1", Long.class);

    private static final DefaultRedisScript<Long> FINALIZE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('EXISTS', KEYS[3]) == 1 then return 0 end; "
                    + "redis.call('SET', KEYS[3], ARGV[1], 'EX', ARGV[2]); "
                    + "redis.call('DEL', KEYS[1]); "
                    + "redis.call('DEL', KEYS[2]); "
                    + "return 1", Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final AiProperties properties;

    public PendingActionService(StringRedisTemplate redis, ObjectMapper mapper, AiProperties properties) {
        this.redis = redis;
        this.mapper = mapper;
        this.properties = properties;
    }

    public PendingAction create(Long userId, String conversationId, String toolName, String args) {
        int ttlSeconds = pendingTtlSeconds();
        long now = System.currentTimeMillis();
        PendingAction action = new PendingAction(UUID.randomUUID().toString(), userId, conversationId,
                toolName, args == null ? "{}" : args, now, now + ttlSeconds * 1000L);
        try {
            redis.opsForValue().set(pendingKey(action.id()), mapper.writeValueAsString(action),
                    Duration.ofSeconds(ttlSeconds));
        } catch (DataAccessException e) {
            log.warn("创建待确认动作失败：tool={}, error={}", toolName, e.getClass().getSimpleName());
            throw new PendingActionUnavailableException();
        } catch (Exception e) {
            throw new IllegalStateException("创建待确认动作失败", e);
        }
        log.debug("创建待确认动作：id={}, userId={}, tool={}, ttl={}s", action.id(), userId, toolName, ttlSeconds);
        return action;
    }

    /** 查询动作详情（只读）；仅发起人可查看，不改变任何状态 */
    public ActionResult view(String id, Long userId) {
        try {
            String raw = redis.opsForValue().get(pendingKey(id));
            if (raw != null) {
                PendingAction action = parse(raw);
                if (!Objects.equals(action.userId(), userId)) {
                    return fail("无权操作该待确认动作", "denied");
                }
                if (System.currentTimeMillis() > action.expiresAt()) {
                    return fail("操作已过期", "expired");
                }
                return new ActionResult(true, null, action, "pending");
            }
            return explainForView(id, userId);
        } catch (DataAccessException e) {
            return redisFailure("view", id, userId, e);
        }
    }

    /** 确认并原子领取；成功后由调用方执行工具。claim 只发生一次，执行结果由 markExecuted/markFailed 写回 */
    public ActionResult claim(String id, Long userId) {        try {
            String raw = redis.opsForValue().get(pendingKey(id));
            if (raw == null) {
                return explainForOperation(id, userId, true);
            }
            PendingAction action = parse(raw);
            if (!Objects.equals(action.userId(), userId)) {
                return fail("无权操作该待确认动作", "denied");
            }
            if (System.currentTimeMillis() > action.expiresAt()) {
                return fail("操作已过期", "expired");
            }
            long now = System.currentTimeMillis();
            ClaimedAction claimed = new ClaimedAction(action, now,
                    now + claimLeaseSeconds() * 1000L, UUID.randomUUID().toString());
            String claimedJson = serialize(claimed);
            Long result = redis.execute(CLAIM_SCRIPT,
                    List.of(pendingKey(id), claimKey(id), startedKey(id), doneKey(id)),
                    raw, claimedJson, String.valueOf(claimLeaseSeconds()), String.valueOf(doneTtlSeconds()));
            if (result != null && result == 1L) {
                return new ActionResult(true, null, action, "processing");
            }
            return explainForOperation(id, userId, true);
        } catch (DataAccessException e) {
            return redisFailure("claim", id, userId, e);
        }
    }

    /** 取消；仅 pending 阶段允许，原子写 done=cancelled，不执行工具 */
    public ActionResult cancel(String id, Long userId) {
        try {
            String raw = redis.opsForValue().get(pendingKey(id));
            if (raw == null) {
                return explainForOperation(id, userId, false);
            }
            PendingAction action = parse(raw);
            if (!Objects.equals(action.userId(), userId)) {
                return fail("无权操作该待确认动作", "denied");
            }
            if (System.currentTimeMillis() > action.expiresAt()) {
                return fail("操作已过期", "expired");
            }
            DoneMarker done = new DoneMarker("cancelled", action.userId(), action.toolName(),
                    System.currentTimeMillis(), null);
            Long result = redis.execute(CANCEL_SCRIPT,
                    List.of(pendingKey(id), claimKey(id), startedKey(id), doneKey(id)),
                    raw, serialize(done), String.valueOf(doneTtlSeconds()));
            if (result != null && result == 1L) {
                return new ActionResult(true, null, action, "cancelled");
            }
            return explainForOperation(id, userId, false);
        } catch (DataAccessException e) {
            return redisFailure("cancel", id, userId, e);
        }
    }

    /** 执行成功：写 done=executed 并删除 claim/started；done TTL 独立于 pending TTL */
    public ActionResult markExecuted(String id, PendingAction action) {
        return finalize(id, action, "executed", null);
    }

    /** 执行失败：写 done=failed + 简短原因；不自动重试、不写成已处理 */
    public ActionResult markFailed(String id, PendingAction action, String reason) {
        return finalize(id, action, "failed", safeReason(reason));
    }

    private ActionResult finalize(String id, PendingAction action, String status, String reason) {
        try {
            DoneMarker done = new DoneMarker(status, action.userId(), action.toolName(),
                    System.currentTimeMillis(), reason);
            Long finalized = redis.execute(FINALIZE_SCRIPT,
                    List.of(claimKey(id), startedKey(id), doneKey(id)),
                    serialize(done), String.valueOf(doneTtlSeconds()));
            if (finalized != null && finalized == 1L) {
                return new ActionResult(true, status, action, status);
            }
            return new ActionResult(false, "操作状态已变更，未重复写入", action, "unknown");
        } catch (DataAccessException e) {
            log.warn("AI 待确认动作状态写回失败：actionId={}, userId={}, tool={}, error={}",
                    id, action == null ? null : action.userId(), action == null ? "?" : action.toolName(),
                    e.getClass().getSimpleName());
            return fail(UNAVAILABLE_MESSAGE, "unknown");
        }
    }

    private ActionResult explainForView(String id, Long userId) {
        String claimRaw = redis.opsForValue().get(claimKey(id));
        if (claimRaw != null) {
            ClaimedAction claim = parseClaimed(claimRaw);
            if (!Objects.equals(claim.action().userId(), userId)) {
                return fail("无权操作该待确认动作", "denied");
            }
            return fail("该操作正在处理中，请稍后查看", "processing");
        }
        String startedRaw = redis.opsForValue().get(startedKey(id));
        if (startedRaw != null) {
            ClaimedAction started = parseClaimed(startedRaw);
            if (!Objects.equals(started.action().userId(), userId)) {
                return fail("无权操作该待确认动作", "denied");
            }
            return fail("该操作上次执行状态未知，请重新发起", "unknown");
        }
        return explainDone(id, userId, "view");
    }

    /** confirm / cancel 的失败解释；confirm=true 时使用确认语义文案 */
    private ActionResult explainForOperation(String id, Long userId, boolean confirm) {
        String claimRaw = redis.opsForValue().get(claimKey(id));
        if (claimRaw != null) {
            ClaimedAction claim = parseClaimed(claimRaw);
            if (!Objects.equals(claim.action().userId(), userId)) {
                return fail("无权操作该待确认动作", "denied");
            }
            return fail(confirm ? "该操作正在处理中，请勿重复确认" : "该操作正在处理中，不能取消", "processing");
        }
        String startedRaw = redis.opsForValue().get(startedKey(id));
        if (startedRaw != null) {
            ClaimedAction started = parseClaimed(startedRaw);
            if (!Objects.equals(started.action().userId(), userId)) {
                return fail("无权操作该待确认动作", "denied");
            }
            return fail(confirm ? "该操作执行状态未知，禁止自动重试；请重新发起新动作"
                    : "该操作执行状态未知，不能取消", "unknown");
        }
        return explainDone(id, userId, confirm ? "confirm" : "cancel");
    }

    private ActionResult explainDone(String id, Long userId, String mode) {
        String doneRaw = redis.opsForValue().get(doneKey(id));
        if (doneRaw == null) {
            return fail("操作不存在或已过期", "expired");
        }
        DoneMarker done = parseDone(doneRaw);
        if (done == null) {
            return fail("操作状态异常，请重新发起", "unknown");
        }
        if (done.userId() != null && !Objects.equals(done.userId(), userId)) {
            return fail("无权操作该待确认动作", "denied");
        }
        String status = normalizeStatus(done.status());
        return switch (status) {
            case "cancelled" -> fail("该操作已取消", "cancelled");
            case "failed" -> {
                String reason = safeReason(done.reason());
                if ("view".equals(mode)) {
                    yield fail("该操作执行失败：" + reason + "，请重新发起", "failed");
                }
                yield fail("confirm".equals(mode)
                        ? "该操作执行失败，不能重复确认；请重新发起新动作"
                        : "该操作执行失败，不能取消", "failed");
            }
            case "executed" -> {
                if ("view".equals(mode)) {
                    yield fail("该操作已处理，不能重复确认", "executed");
                }
                yield fail("confirm".equals(mode) ? "该操作已处理，不能重复确认" : "该操作已处理，不能取消", "executed");
            }
            default -> fail("该操作状态异常，请重新发起", "unknown");
        };
    }

    /** 审计日志：userId、tool、args 摘要、结果；不打印完整指令或 Key */
    public void audit(Long userId, PendingAction action, String result) {
        String tool = action == null ? "?" : action.toolName();
        String actionId = action == null ? "?" : action.id();
        String argsSummary = action == null ? "" : summarize(action.args());
        log.info("AI_ACTION_AUDIT userId={} actionId={} tool={} argsSummary={} result={}",
                userId, actionId, tool, argsSummary, summarize(result));
    }

    private ActionResult redisFailure(String operation, String id, Long userId, DataAccessException e) {
        log.warn("AI 待确认动作 Redis 操作失败：op={}, actionId={}, userId={}, error={}",
                operation, id, userId, e.getClass().getSimpleName());
        return fail(UNAVAILABLE_MESSAGE, "unknown");
    }

    private String summarize(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() > 200 ? flat.substring(0, 200) + "…" : flat;
    }

    private String safeReason(String reason) {
        String flat = summarize(reason);
        return flat.isEmpty() ? "原因未知" : flat;
    }

    private static String normalizeStatus(String status) {
        return "confirmed".equals(status) ? "executed" : status;
    }

    private PendingAction parse(String raw) {
        try {
            return mapper.readValue(raw, PendingAction.class);
        } catch (Exception e) {
            throw new IllegalStateException("待确认动作数据损坏", e);
        }
    }

    private ClaimedAction parseClaimed(String raw) {
        try {
            return mapper.readValue(raw, ClaimedAction.class);
        } catch (Exception e) {
            throw new IllegalStateException("待确认动作领取数据损坏", e);
        }
    }

    private DoneMarker parseDone(String raw) {
        try {
            return mapper.readValue(raw, DoneMarker.class);
        } catch (Exception e) {
            return null;
        }
    }

    private String serialize(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("序列化待确认动作状态失败", e);
        }
    }

    private int pendingTtlSeconds() {
        return Math.max(1, properties.getActions().getPendingTtlSeconds());
    }

    private int claimLeaseSeconds() {
        return Math.max(1, properties.getActions().getClaimLeaseSeconds());
    }

    private int doneTtlSeconds() {
        return Math.max(1, properties.getActions().getDoneTtlSeconds());
    }

    private static String pendingKey(String id) {
        return PENDING_PREFIX + id;
    }

    private static String claimKey(String id) {
        return CLAIM_PREFIX + id;
    }

    private static String startedKey(String id) {
        return STARTED_PREFIX + id;
    }

    private static String doneKey(String id) {
        return DONE_PREFIX + id;
    }

    private static ActionResult fail(String message, String status) {
        return new ActionResult(false, message, null, status);
    }

    /** 供 chat 工具路径识别“确认服务不可用”；GovernedToolCallback 会转成工具安全文案 */
    public static class PendingActionUnavailableException extends RuntimeException {
        public PendingActionUnavailableException() {
            super("待确认动作存储暂不可用");
        }
    }

    public record ActionResult(boolean success, String message, PendingAction action, String status) {
        public ActionResult(boolean success, String message, PendingAction action) {
            this(success, message, action, null);
        }
    }

    record ClaimedAction(PendingAction action, long claimedAt, long leaseExpiresAt, String token) {
    }

    record DoneMarker(String status, Long userId, String toolName, long at, String reason) {
    }
}
