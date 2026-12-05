package com.cheeseocean.im.common.core.store.session.redis;

import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.dto.user.WsTicketPrincipal;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.session.SessionStateStore;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public class RedisSessionStateStore implements SessionStateStore {

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final DefaultRedisScript<String> consumeWsTicketScript;
    private final DefaultRedisScript<Long> addSetWithMaxTtlScript;
    private final DefaultRedisScript<Long> registerDeviceSessionScript;
    @SuppressWarnings("rawtypes")
    private final DefaultRedisScript<List> advanceDeviceGenerationScript;

    public RedisSessionStateStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.consumeWsTicketScript = new DefaultRedisScript<>(consumeWsTicketLua(), String.class);
        this.addSetWithMaxTtlScript = new DefaultRedisScript<>(addSetWithMaxTtlLua(), Long.class);
        this.registerDeviceSessionScript = new DefaultRedisScript<>(registerDeviceSessionLua(), Long.class);
        this.advanceDeviceGenerationScript = new DefaultRedisScript<>(advanceDeviceGenerationLua(), List.class);
    }

    @Override
    public void save(SessionPrincipal session, long ttlMs) {
        redisTemplate.opsForValue().set(RedisKeys.userSession(session.getSessionId()), writeJson(session), ttlMs, TimeUnit.MILLISECONDS);
        addToSetMonotonicTtl(RedisKeys.userSessions(session.getUserId()), session.getSessionId(), ttlMs);
        if (session.getDeviceId() != null && !session.getDeviceId().isBlank()) {
            redisTemplate.opsForValue().set(RedisKeys.deviceSession(session.getUserId(), session.getDeviceId()),
                    session.getSessionId(), ttlMs, TimeUnit.MILLISECONDS);
            addToSetMonotonicTtl(RedisKeys.deviceSessions(session.getUserId(), session.getDeviceId()), session.getSessionId(), ttlMs);
        }
    }

    @Override
    public void save(SessionPrincipal session) {
        redisTemplate.opsForValue().set(RedisKeys.userSession(session.getSessionId()), writeJson(session));
    }

    @Override
    public boolean saveForDeviceGeneration(SessionPrincipal session, long expectedGeneration, long ttlMs) {
        session.setDeviceGeneration(expectedGeneration);
        redisTemplate.opsForValue().set(RedisKeys.userSession(session.getSessionId()), writeJson(session), ttlMs, TimeUnit.MILLISECONDS);
        addToSetMonotonicTtl(RedisKeys.userSessions(session.getUserId()), session.getSessionId(), ttlMs);
        if (session.getDeviceId() == null || session.getDeviceId().isBlank()) {
            return true;
        }
        Long registered = redisTemplate.execute(
                registerDeviceSessionScript,
                List.of(
                        RedisKeys.deviceRevokeGeneration(session.getUserId(), session.getDeviceId()),
                        RedisKeys.deviceSessions(session.getUserId(), session.getDeviceId())
                ),
                String.valueOf(expectedGeneration),
                session.getSessionId(),
                String.valueOf(Math.max(1L, ttlMs))
        );
        if (registered == null || registered != 1L) {
            return false;
        }
        redisTemplate.opsForValue().set(
                RedisKeys.deviceSession(session.getUserId(), session.getDeviceId()),
                session.getSessionId(),
                ttlMs,
                TimeUnit.MILLISECONDS);
        return true;
    }

    @Override
    public long getDeviceGeneration(String userId, String deviceId) {
        if (userId == null || userId.isBlank() || deviceId == null || deviceId.isBlank()) {
            return 0L;
        }
        String raw = redisTemplate.opsForValue().get(RedisKeys.deviceRevokeGeneration(userId, deviceId));
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            return Math.max(0L, Long.parseLong(raw.trim()));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    @Override
    public DeviceRevocationSnapshot advanceDeviceGeneration(String userId, String deviceId, long generationTtlMs) {
        if (userId == null || userId.isBlank() || deviceId == null || deviceId.isBlank()) {
            return new DeviceRevocationSnapshot(0L, List.of());
        }
        List<?> raw = redisTemplate.execute(
                advanceDeviceGenerationScript,
                List.of(
                        RedisKeys.deviceRevokeGeneration(userId, deviceId),
                        RedisKeys.deviceSessions(userId, deviceId)
                ),
                String.valueOf(Math.max(1L, generationTtlMs))
        );
        if (raw == null || raw.isEmpty()) {
            throw new IllegalStateException("推进设备撤销代际失败: userId=" + userId + ", deviceId=" + deviceId);
        }
        long newGeneration = Long.parseLong(String.valueOf(raw.get(0)));
        List<String> sessionIds = new ArrayList<>(Math.max(0, raw.size() - 1));
        for (int i = 1; i < raw.size(); i++) {
            Object entry = raw.get(i);
            if (entry != null) {
                String sessionId = String.valueOf(entry);
                if (!sessionId.isBlank()) {
                    sessionIds.add(sessionId);
                }
            }
        }
        return new DeviceRevocationSnapshot(newGeneration, sessionIds);
    }

    @Override
    public void removeDeviceSessionIndex(String userId, String deviceId, String sessionId) {
        if (userId == null || userId.isBlank()
                || deviceId == null || deviceId.isBlank()
                || sessionId == null || sessionId.isBlank()) {
            return;
        }
        redisTemplate.opsForSet().remove(RedisKeys.deviceSessions(userId, deviceId), sessionId);
    }

    @Override
    public void updateSession(SessionPrincipal session, long ttlMs) {
        redisTemplate.opsForValue().set(
                RedisKeys.userSession(session.getSessionId()),
                writeJson(session),
                ttlMs,
                TimeUnit.MILLISECONDS);
    }

    @Override
    public SessionPrincipal findBySessionId(String sessionId) {
        return readJson(redisTemplate.opsForValue().get(RedisKeys.userSession(sessionId)), SessionPrincipal.class);
    }

    @Override
    public List<SessionPrincipal> findByUserId(String userId) {
        Set<String> sessionIds = redisTemplate.opsForSet().members(RedisKeys.userSessions(userId));
        if (sessionIds == null || sessionIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> keys = new ArrayList<>(sessionIds.size());
        for (String sessionId : sessionIds) {
            keys.add(RedisKeys.userSession(sessionId));
        }
        List<String> values = RedisClusterSafeBatchExecutor.executeGets(redisTemplate, keys);
        List<SessionPrincipal> sessions = new ArrayList<>(values.size());
        for (String raw : values) {
            SessionPrincipal session = readJson(raw, SessionPrincipal.class);
            if (session != null) {
                sessions.add(session);
            }
        }
        return sessions;
    }

    @Override
    public SessionPrincipal findByDevice(String userId, String deviceId) {
        String sessionId = redisTemplate.opsForValue().get(RedisKeys.deviceSession(userId, deviceId));
        return sessionId == null ? null : findBySessionId(sessionId);
    }

    @Override
    public void saveWsTicket(WsTicketPrincipal ticket, long ttlMs) {
        redisTemplate.opsForValue().set(RedisKeys.wsTicket(ticket.getTicket()), writeJson(ticket), ttlMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public WsTicketPrincipal findWsTicket(String ticket) {
        return readJson(redisTemplate.opsForValue().get(RedisKeys.wsTicket(ticket)), WsTicketPrincipal.class);
    }

    @Override
    public WsTicketPrincipal consumeWsTicket(String ticket) {
        if (ticket == null || ticket.isBlank()) {
            return null;
        }
        String value = redisTemplate.execute(
                consumeWsTicketScript,
                Collections.singletonList(RedisKeys.wsTicket(ticket))
        );
        WsTicketPrincipal principal = readJson(value, WsTicketPrincipal.class);
        if (principal == null) {
            return null;
        }
        principal.setUsed(true);
        return principal;
    }

    private void addToSetMonotonicTtl(String key, String member, long ttlMs) {
        redisTemplate.execute(
                addSetWithMaxTtlScript,
                Collections.singletonList(key),
                member,
                String.valueOf(Math.max(1L, ttlMs))
        );
    }

    private String addSetWithMaxTtlLua() {
        return """
                local key = KEYS[1]
                local member = ARGV[1]
                local ttlMs = tonumber(ARGV[2]) or 0
                redis.call('SADD', key, member)
                if ttlMs > 0 then
                    local pttl = redis.call('PTTL', key)
                    if pttl < ttlMs then
                        redis.call('PEXPIRE', key, ttlMs)
                    end
                end
                return 1
                """;
    }

    private String registerDeviceSessionLua() {
        return """
                local genKey = KEYS[1]
                local sessionsKey = KEYS[2]
                local expectedGen = tonumber(ARGV[1]) or 0
                local sessionId = ARGV[2]
                local ttlMs = tonumber(ARGV[3]) or 0
                local currentGen = tonumber(redis.call('GET', genKey) or '0') or 0
                if currentGen > expectedGen then
                    return 0
                end
                redis.call('SADD', sessionsKey, sessionId)
                if ttlMs > 0 then
                    local pttl = redis.call('PTTL', sessionsKey)
                    if pttl < ttlMs then
                        redis.call('PEXPIRE', sessionsKey, ttlMs)
                    end
                end
                return 1
                """;
    }

    private String advanceDeviceGenerationLua() {
        return """
                local genKey = KEYS[1]
                local sessionsKey = KEYS[2]
                local ttlMs = tonumber(ARGV[1]) or 0
                local newGen = redis.call('INCR', genKey)
                if ttlMs > 0 then
                    local pttl = redis.call('PTTL', genKey)
                    if pttl < ttlMs then
                        redis.call('PEXPIRE', genKey, ttlMs)
                    end
                end
                local members = redis.call('SMEMBERS', sessionsKey)
                local result = { tostring(newGen) }
                for _, sid in ipairs(members) do
                    table.insert(result, sid)
                end
                return result
                """;
    }

    private String consumeWsTicketLua() {
        return """
                local key = KEYS[1]
                local value = redis.call('GET', key)
                if not value then
                    return nil
                end
                redis.call('DEL', key)
                return value
                """;
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("会话状态序列化失败", exception);
        }
    }

    private <T> T readJson(String value, Class<T> type) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.readValue(value, type);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("会话状态反序列化失败", exception);
        }
    }
}
