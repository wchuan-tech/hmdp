package com.xiangli.modules.ai.memory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import java.util.function.UnaryOperator;

/** Redis-backed bounded session history with TTL and shared compaction progress. */
public class RedisChatMemoryRepository implements AiMemoryStore {
    private static final String PREFIX = "xiangli:ai:memory:";
    private static final String INDEX = PREFIX + "sessions";
    private static final int MAX_CAS_ATTEMPTS = 16;
    private static final DefaultRedisScript<Long> TRIM_SCRIPT = new DefaultRedisScript<>(
            "local size = redis.call('ZCARD', KEYS[1]); "
                    + "local excess = size - tonumber(ARGV[1]); "
                    + "if excess <= 0 then return 0 end; "
                    + "local expired = redis.call('ZRANGE', KEYS[1], 0, excess - 1); "
                    + "for _, key in ipairs(expired) do redis.call('DEL', key); "
                    + "redis.call('ZREM', KEYS[1], key); end; "
                    + "return #expired", Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final int capacity;
    private final Duration ttl;

    public record StoredMessage(String role, String text) {}
    public record StoredSummary(String text, long upToMessageCount) {}
    public record SessionState(List<StoredMessage> messages, long offset, StoredSummary summary) {
        public SessionState {
            messages = messages == null ? List.of() : List.copyOf(messages);
        }
    }

    public RedisChatMemoryRepository(StringRedisTemplate redis, ObjectMapper mapper, int capacity, int ttlDays) {
        this.redis = redis;
        this.mapper = mapper;
        this.capacity = Math.max(1, capacity);
        this.ttl = Duration.ofDays(Math.max(1, ttlDays));
    }

    private String key(String id) { return PREFIX + "conversation:" + id; }

    @Override
    public List<String> findConversationIds() {
        Set<String> ids = redis.opsForZSet().range(INDEX, 0, -1);
        if (ids == null) return List.of();
        return ids.stream().map(k -> k.substring(PREFIX.length() + "conversation:".length())).toList();
    }

    @Override
    public List<Message> findByConversationId(String id) {
        SessionState state = read(id);
        touch(id);
        List<Message> messages = new ArrayList<>(state.messages().size());
        for (StoredMessage message : state.messages()) {
            if ("user".equals(message.role())) messages.add(new UserMessage(message.text()));
            else if ("assistant".equals(message.role())) messages.add(new AssistantMessage(message.text()));
        }
        return messages;
    }

    @Override
    public void saveAll(String id, List<Message> messages) {
        List<StoredMessage> incoming = new ArrayList<>();
        if (messages != null) for (Message message : messages) {
            MessageType type = message.getMessageType();
            if (type == MessageType.USER) incoming.add(new StoredMessage("user", message.getText()));
            else if (type == MessageType.ASSISTANT) incoming.add(new StoredMessage("assistant", message.getText()));
        }
        mutate(id, old -> new SessionState(
                mergeConcurrentAppends(old.messages(), incoming), old.offset(), old.summary()));
    }

    @Override
    public void appendedTurn(String id, int previousSize) {
        mutate(id, old -> {
            long offset = old.offset() + Math.max(0, previousSize + 2 - old.messages().size());
            return new SessionState(old.messages(), offset, old.summary());
        });
    }

    @Override
    public AiChatMemory.Progress progress(String id) {
        SessionState state = read(id);
        touch(id);
        StoredSummary summary = state.summary();
        return new AiChatMemory.Progress(state.offset(), summary == null ? null
                : new AiChatMemory.Summary(summary.text(), summary.upToMessageCount()));
    }

    @Override
    public void saveSummary(String id, AiChatMemory.Summary summary) {
        mutate(id, old -> {
            StoredSummary stored = old.summary();
            if (stored == null || summary.upToMessageCount() > stored.upToMessageCount()) {
                stored = new StoredSummary(summary.text(), summary.upToMessageCount());
            }
            return new SessionState(old.messages(), old.offset(), stored);
        });
    }

    @Override
    public void deleteByConversationId(String id) {
        String sessionKey = key(id);
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            Boolean committed = redis.execute(new SessionCallback<>() {
                @Override
                @SuppressWarnings("unchecked")
                public <K, V> Boolean execute(RedisOperations<K, V> rawOperations) {
                    RedisOperations<String, String> operations = (RedisOperations<String, String>) rawOperations;
                    operations.watch(sessionKey);
                    operations.multi();
                    operations.delete(sessionKey);
                    operations.opsForZSet().remove(INDEX, sessionKey);
                    List<Object> results = operations.exec();
                    return results != null && !results.isEmpty();
                }
            });
            if (Boolean.TRUE.equals(committed)) return;
            backoff(attempt);
        }
        throw new IllegalStateException("Could not clear AI session after concurrent updates");
    }

    private void mutate(String id, UnaryOperator<SessionState> change) {
        String sessionKey = key(id);
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            Boolean committed = redis.execute(new SessionCallback<>() {
                @Override
                @SuppressWarnings("unchecked")
                public <K, V> Boolean execute(RedisOperations<K, V> rawOperations) {
                    RedisOperations<String, String> operations = (RedisOperations<String, String>) rawOperations;
                    operations.watch(sessionKey);
                    SessionState current = read(operations, sessionKey);
                    SessionState updated = change.apply(current);
                    String json = serialize(updated);

                    operations.multi();
                    operations.opsForValue().set(sessionKey, json, ttl);
                    operations.opsForZSet().add(INDEX, sessionKey, System.currentTimeMillis());
                    operations.expire(INDEX, ttl);
                    List<Object> results = operations.exec();
                    return results != null && !results.isEmpty();
                }
            });
            if (Boolean.TRUE.equals(committed)) {
                trim();
                return;
            }
            backoff(attempt);
        }
        throw new IllegalStateException("Could not update AI session after concurrent writes");
    }

    private void touch(String id) {
        String sessionKey = key(id);
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            Boolean touched = redis.execute(new SessionCallback<>() {
                @Override
                @SuppressWarnings("unchecked")
                public <K, V> Boolean execute(RedisOperations<K, V> rawOperations) {
                    RedisOperations<String, String> operations = (RedisOperations<String, String>) rawOperations;
                    operations.watch(sessionKey);
                    if (!Boolean.TRUE.equals(operations.hasKey(sessionKey))) return false;
                    operations.multi();
                    operations.expire(sessionKey, ttl);
                    operations.opsForZSet().add(INDEX, sessionKey, System.currentTimeMillis());
                    operations.expire(INDEX, ttl);
                    List<Object> results = operations.exec();
                    return results != null && !results.isEmpty();
                }
            });
            if (Boolean.TRUE.equals(touched)) return;
            if (Boolean.FALSE.equals(touched)) return;
            backoff(attempt);
        }
        throw new IllegalStateException("Could not refresh AI session after concurrent updates");
    }

    private SessionState read(String id) {
        return read(redis, key(id));
    }

    private SessionState read(RedisOperations<String, String> operations, String sessionKey) {
        String json = operations.opsForValue().get(sessionKey);
        if (json == null) return new SessionState(List.of(), 0, null);
        try {
            return mapper.readValue(json, SessionState.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("AI session data is invalid", e);
        }
    }

    private String serialize(SessionState state) {
        try {
            return mapper.writeValueAsString(state);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize AI session", e);
        }
    }

    private static List<StoredMessage> mergeConcurrentAppends(List<StoredMessage> current,
                                                               List<StoredMessage> incoming) {
        if (current.equals(incoming)) return current;
        if (incoming.isEmpty() || current.isEmpty()) return incoming;
        if (isPrefix(current, incoming)) return incoming;
        if (isPrefix(incoming, current)) return current;

        int commonPrefix = 0;
        while (commonPrefix < current.size() && commonPrefix < incoming.size()
                && current.get(commonPrefix).equals(incoming.get(commonPrefix))) {
            commonPrefix++;
        }

        List<StoredMessage> merged = new ArrayList<>(current);
        if (commonPrefix > 0) {
            merged.addAll(incoming.subList(commonPrefix, incoming.size()));
        } else {
            int overlap = Math.min(current.size(), incoming.size());
            while (overlap > 0 && !current.subList(current.size() - overlap, current.size())
                    .equals(incoming.subList(0, overlap))) {
                overlap--;
            }
            merged.addAll(incoming.subList(overlap, incoming.size()));
        }

        return List.copyOf(merged);
    }

    private static boolean isPrefix(List<StoredMessage> prefix, List<StoredMessage> value) {
        return prefix.size() <= value.size() && value.subList(0, prefix.size()).equals(prefix);
    }

    private static void backoff(int attempt) {
        LockSupport.parkNanos(Duration.ofMillis(Math.min(attempt + 1L, 8L)).toNanos());
        if (Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("Interrupted while retrying concurrent AI session update");
        }
    }

    private void trim() {
        redis.execute(TRIM_SCRIPT, List.of(INDEX), Integer.toString(capacity));
    }
}
