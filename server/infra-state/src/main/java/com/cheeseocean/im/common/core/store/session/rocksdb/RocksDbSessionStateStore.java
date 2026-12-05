package com.cheeseocean.im.common.core.store.session.rocksdb;

import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.dto.user.WsTicketPrincipal;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.rocksdb.RocksDbSupport;
import com.cheeseocean.im.common.core.store.session.SessionStateStore;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class RocksDbSessionStateStore implements SessionStateStore {

    private final RocksDbSupport support;

    public RocksDbSessionStateStore() {
        this(new RocksDbSupport());
    }

    public RocksDbSessionStateStore(java.nio.file.Path dataDirectory, com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        this(new RocksDbSupport(dataDirectory, objectMapper));
    }

    public RocksDbSessionStateStore(RocksDbSupport support) {
        this.support = support;
    }

    @Override
    public synchronized void save(SessionPrincipal session, long ttlMs) {
        Duration ttl = Duration.ofMillis(ttlMs);
        support.put(RedisKeys.userSession(session.getSessionId()), session, ttl);
        support.addToSet(RedisKeys.userSessions(session.getUserId()), session.getSessionId(), ttl);
        if (session.getDeviceId() != null && !session.getDeviceId().isBlank()) {
            support.put(RedisKeys.deviceSession(session.getUserId(), session.getDeviceId()), session.getSessionId(), ttl);
            support.addToSet(RedisKeys.deviceSessions(session.getUserId(), session.getDeviceId()), session.getSessionId(), ttl);
        }
    }

    @Override
    public synchronized void save(SessionPrincipal session) {
        support.put(RedisKeys.userSession(session.getSessionId()), session, null);
    }

    @Override
    public synchronized boolean saveForDeviceGeneration(SessionPrincipal session, long expectedGeneration, long ttlMs) {
        Duration ttl = Duration.ofMillis(ttlMs);
        session.setDeviceGeneration(expectedGeneration);
        support.put(RedisKeys.userSession(session.getSessionId()), session, ttl);
        support.addToSet(RedisKeys.userSessions(session.getUserId()), session.getSessionId(), ttl);
        if (session.getDeviceId() == null || session.getDeviceId().isBlank()) {
            return true;
        }
        long currentGen = getDeviceGeneration(session.getUserId(), session.getDeviceId());
        if (currentGen > expectedGeneration) {
            return false;
        }
        support.addToSet(RedisKeys.deviceSessions(session.getUserId(), session.getDeviceId()), session.getSessionId(), ttl);
        support.put(RedisKeys.deviceSession(session.getUserId(), session.getDeviceId()), session.getSessionId(), ttl);
        return true;
    }

    @Override
    public synchronized long getDeviceGeneration(String userId, String deviceId) {
        if (userId == null || userId.isBlank() || deviceId == null || deviceId.isBlank()) {
            return 0L;
        }
        Long generation = support.get(RedisKeys.deviceRevokeGeneration(userId, deviceId), Long.class);
        return generation == null ? 0L : Math.max(0L, generation);
    }

    @Override
    public synchronized DeviceRevocationSnapshot advanceDeviceGeneration(String userId, String deviceId, long generationTtlMs) {
        if (userId == null || userId.isBlank() || deviceId == null || deviceId.isBlank()) {
            return new DeviceRevocationSnapshot(0L, List.of());
        }
        long nextGeneration = getDeviceGeneration(userId, deviceId) + 1L;
        Duration ttl = generationTtlMs > 0 ? Duration.ofMillis(generationTtlMs) : null;
        support.putWithMaxTtl(RedisKeys.deviceRevokeGeneration(userId, deviceId), nextGeneration, ttl);
        Set<String> members = support.members(RedisKeys.deviceSessions(userId, deviceId));
        return new DeviceRevocationSnapshot(nextGeneration, new ArrayList<>(members));
    }

    @Override
    public synchronized void removeDeviceSessionIndex(String userId, String deviceId, String sessionId) {
        if (userId == null || userId.isBlank()
                || deviceId == null || deviceId.isBlank()
                || sessionId == null || sessionId.isBlank()) {
            return;
        }
        support.removeFromSet(RedisKeys.deviceSessions(userId, deviceId), sessionId);
    }

    @Override
    public synchronized void updateSession(SessionPrincipal session, long ttlMs) {
        support.put(
                RedisKeys.userSession(session.getSessionId()),
                session,
                Duration.ofMillis(ttlMs));
    }

    @Override
    public synchronized SessionPrincipal findBySessionId(String sessionId) {
        return support.get(RedisKeys.userSession(sessionId), SessionPrincipal.class);
    }

    @Override
    public synchronized List<SessionPrincipal> findByUserId(String userId) {
        Set<String> sessionIds = support.members(RedisKeys.userSessions(userId));
        if (sessionIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<SessionPrincipal> sessions = new ArrayList<>();
        for (String sessionId : sessionIds) {
            SessionPrincipal session = findBySessionId(sessionId);
            if (session != null) {
                sessions.add(session);
            }
        }
        return sessions;
    }

    @Override
    public synchronized SessionPrincipal findByDevice(String userId, String deviceId) {
        String sessionId = support.get(RedisKeys.deviceSession(userId, deviceId), String.class);
        return sessionId == null ? null : findBySessionId(String.valueOf(sessionId));
    }

    @Override
    public synchronized void saveWsTicket(WsTicketPrincipal ticket, long ttlMs) {
        support.put(RedisKeys.wsTicket(ticket.getTicket()), ticket, Duration.ofMillis(ttlMs));
    }

    @Override
    public synchronized WsTicketPrincipal findWsTicket(String ticket) {
        return support.get(RedisKeys.wsTicket(ticket), WsTicketPrincipal.class);
    }

    @Override
    public synchronized WsTicketPrincipal consumeWsTicket(String ticket) {
        String key = RedisKeys.wsTicket(ticket);
        WsTicketPrincipal principal = support.get(key, WsTicketPrincipal.class);
        if (principal == null) {
            return null;
        }
        support.delete(key);
        principal.setUsed(true);
        return principal;
    }
}
