package com.xiangli.modules.ai.agent.action;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiangli.modules.ai.AiProperties;
import lombok.extern.slf4j.Slf4j;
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
 * 安全要点：
 * <ul>
 *   <li>动作原始参数原样保存/返回，不截断；确认只能由发起人触发；</li>
 *   <li>用 Lua 脚本做「比对原值 → 删除 pending → 写入 done 标记」的原子领取，保证 confirm/cancel 最多成功一次；</li>
 *   <li>他人、过期、已处理分别返回明确原因，且不改变当前状态；</li>
 *   <li>所有执行/取消写审计日志（userId、tool、args 摘要、结果）。</li>
 * </ul>
 */
@Slf4j
@Component
public class PendingActionService {

    static final String PENDING_PREFIX = "xiangli:ai:action:";
    static final String DONE_PREFIX = "xiangli:ai:action:done:";

    private static final DefaultRedisScript<Long> CLAIM_SCRIPT = new DefaultRedisScript<>(
            "local current = redis.call('GET', KEYS[1]); "
                    + "if not current then return 0 end; "
                    + "if current ~= ARGV[1] then return 0 end; "
                    + "redis.call('DEL', KEYS[1]); "
                    + "redis.call('SET', KEYS[2], ARGV[2], 'EX', ARGV[3]); "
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
        int ttlSeconds = ttlSeconds();
        long now = System.currentTimeMillis();
        PendingAction action = new PendingAction(UUID.randomUUID().toString(), userId, conversationId,
                toolName, args == null ? "{}" : args, now, now + ttlSeconds * 1000L);
        try {
            redis.opsForValue().set(pendingKey(action.id()), mapper.writeValueAsString(action),
                    Duration.ofSeconds(ttlSeconds));
        } catch (Exception e) {
            throw new IllegalStateException("创建待确认动作失败", e);
        }
        log.debug("创建待确认动作：id={}, userId={}, tool={}, ttl={}s", action.id(), userId, toolName, ttlSeconds);
        return action;
    }

    /** 查询动作详情（只读）；仅发起人可查看 */
    public ActionResult view(String id, Long userId) {
        String key = pendingKey(id);
        String raw = redis.opsForValue().get(key);
        if (raw == null) {
            return alreadyOrMissing(id, userId);
        }
        PendingAction action = parse(raw);
        if (!Objects.equals(action.userId(), userId)) {
            return fail("无权操作该待确认动作");
        }
        if (System.currentTimeMillis() > action.expiresAt()) {
            return fail("操作已过期");
        }
        return new ActionResult(true, null, action);
    }

    /** 确认并原子领取；成功后由调用方执行工具，且只能执行一次 */
    public ActionResult claim(String id, Long userId) {
        return consume(id, userId, "confirmed");
    }

    /** 取消并原子领取；不执行工具 */
    public ActionResult cancel(String id, Long userId) {
        return consume(id, userId, "cancelled");
    }

    private ActionResult consume(String id, Long userId, String status) {
        String key = pendingKey(id);
        String raw = redis.opsForValue().get(key);
        if (raw == null) {
            return alreadyOrMissing(id, userId);
        }
        PendingAction action = parse(raw);
        if (!Objects.equals(action.userId(), userId)) {
            return fail("无权操作该待确认动作");
        }
        if (System.currentTimeMillis() > action.expiresAt()) {
            return fail("操作已过期");
        }
        int ttlSeconds = ttlSeconds();
        String done = serialize(new DoneMarker(status, action.userId(), action.toolName(), System.currentTimeMillis()));
        Long claimed = redis.execute(CLAIM_SCRIPT, List.of(key, doneKey(id)), raw, done, String.valueOf(ttlSeconds));
        if (claimed != null && claimed == 1L) {
            return new ActionResult(true, null, action);
        }
        return alreadyOrMissing(id, userId);
    }

    private ActionResult alreadyOrMissing(String id, Long userId) {
        String doneRaw = redis.opsForValue().get(doneKey(id));
        if (doneRaw != null) {
            DoneMarker done = parseDone(doneRaw);
            if (done != null && done.userId() != null && !Objects.equals(done.userId(), userId)) {
                return fail("无权操作该待确认动作");
            }
            if (done != null && "cancelled".equals(done.status())) {
                return fail("该操作已取消");
            }
            return fail("该操作已处理，不能重复确认");
        }
        return fail("操作不存在或已过期");
    }

    /** 审计日志：userId、tool、args 摘要、结果；不打印完整指令或 Key */
    public void audit(Long userId, PendingAction action, String result) {
        String tool = action == null ? "?" : action.toolName();
        String actionId = action == null ? "?" : action.id();
        String argsSummary = action == null ? "" : summarize(action.args());
        log.info("AI_ACTION_AUDIT userId={} actionId={} tool={} argsSummary={} result={}",
                userId, actionId, tool, argsSummary, summarize(result));
    }

    private String summarize(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() > 200 ? flat.substring(0, 200) + "…" : flat;
    }

    private PendingAction parse(String raw) {
        try {
            return mapper.readValue(raw, PendingAction.class);
        } catch (Exception e) {
            throw new IllegalStateException("待确认动作数据损坏", e);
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

    private int ttlSeconds() {
        return Math.max(1, properties.getActions().getPendingTtlSeconds());
    }

    private static String pendingKey(String id) {
        return PENDING_PREFIX + id;
    }

    private static String doneKey(String id) {
        return DONE_PREFIX + id;
    }

    private static ActionResult fail(String message) {
        return new ActionResult(false, message, null);
    }

    public record ActionResult(boolean success, String message, PendingAction action) {
    }

    private record DoneMarker(String status, Long userId, String toolName, long at) {
    }
}
