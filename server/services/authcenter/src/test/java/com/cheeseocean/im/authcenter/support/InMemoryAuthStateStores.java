package com.cheeseocean.im.authcenter.support;

import com.cheeseocean.im.common.api.dto.user.WsTicketPrincipal;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.core.store.session.SessionStateStore;
import com.cheeseocean.im.common.core.store.session.UserSecurityStateStore;
import com.cheeseocean.im.common.core.store.session.refresh.RefreshTokenStateStore;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 鉴权单元测试用内存状态存储实现，严格复现单调版本、设备代际栅栏与 refresh family 轮换语义。
 */
public final class InMemoryAuthStateStores {

    private InMemoryAuthStateStores() {
    }

    public static final class InMemoryUserSecurityStateStore implements UserSecurityStateStore {

        private final Map<String, UserSecurityState> states = new ConcurrentHashMap<>();

        @Override
        public UserSecurityState findByUserId(String userId) {
            return copySecurity(states.get(userId));
        }

        @Override
        public synchronized UserSecurityState putIfNewer(UserSecurityState state, long ttlMs) {
            UserSecurityState current = states.get(state.getUserId());
            if (current != null && !isNewer(state, current)) {
                return copySecurity(current);
            }
            UserSecurityState stored = copySecurity(state);
            states.put(state.getUserId(), stored);
            return copySecurity(stored);
        }

        @Override
        public void evict(String userId) {
            states.remove(userId);
        }

        private static boolean isNewer(UserSecurityState incoming, UserSecurityState existing) {
            if (incoming.getTokenVersion() != existing.getTokenVersion()) {
                return incoming.getTokenVersion() > existing.getTokenVersion();
            }
            return incoming.getUpdatedAt() > existing.getUpdatedAt();
        }

        private static UserSecurityState copySecurity(UserSecurityState src) {
            if (src == null) {
                return null;
            }
            UserSecurityState copy = new UserSecurityState();
            copy.setUserId(src.getUserId());
            copy.setTokenVersion(src.getTokenVersion());
            copy.setBanned(src.isBanned());
            copy.setUpdatedAt(src.getUpdatedAt());
            return copy;
        }
    }

    public static final class InMemorySessionStateStore implements SessionStateStore {

        private final Map<String, SessionPrincipal> sessions = new ConcurrentHashMap<>();
        private final Map<String, Set<String>> userSessions = new ConcurrentHashMap<>();
        private final Map<String, String> latestDeviceSession = new ConcurrentHashMap<>();
        private final Map<String, Set<String>> deviceSessions = new ConcurrentHashMap<>();
        private final Map<String, Long> deviceGenerations = new ConcurrentHashMap<>();
        private final Map<String, WsTicketPrincipal> wsTickets = new ConcurrentHashMap<>();

        @Override
        public synchronized void save(SessionPrincipal session, long ttlMs) {
            sessions.put(session.getSessionId(), copySession(session));
            userSessions.computeIfAbsent(session.getUserId(), k -> new LinkedHashSet<>()).add(session.getSessionId());
            String deviceKey = deviceKey(session.getUserId(), session.getDeviceId());
            latestDeviceSession.put(deviceKey, session.getSessionId());
            deviceSessions.computeIfAbsent(deviceKey, k -> new LinkedHashSet<>()).add(session.getSessionId());
        }

        @Override
        public void save(SessionPrincipal session) {
            save(session, 0L);
        }

        @Override
        public synchronized void updateSession(SessionPrincipal session, long ttlMs) {
            sessions.put(session.getSessionId(), copySession(session));
        }

        @Override
        public synchronized SessionPrincipal findBySessionId(String sessionId) {
            return copySession(sessions.get(sessionId));
        }

        @Override
        public synchronized List<SessionPrincipal> findByUserId(String userId) {
            Set<String> ids = userSessions.get(userId);
            if (ids == null) {
                return List.of();
            }
            List<SessionPrincipal> result = new ArrayList<>();
            for (String id : ids) {
                SessionPrincipal session = sessions.get(id);
                if (session != null) {
                    result.add(copySession(session));
                }
            }
            return result;
        }

        @Override
        public synchronized SessionPrincipal findByDevice(String userId, String deviceId) {
            String sid = latestDeviceSession.get(deviceKey(userId, deviceId));
            return sid == null ? null : copySession(sessions.get(sid));
        }

        @Override
        public void saveWsTicket(WsTicketPrincipal ticket, long ttlMs) {
            wsTickets.put(ticket.getTicket(), ticket);
        }

        @Override
        public WsTicketPrincipal findWsTicket(String ticket) {
            return wsTickets.get(ticket);
        }

        @Override
        public WsTicketPrincipal consumeWsTicket(String ticket) {
            return wsTickets.remove(ticket);
        }

        @Override
        public synchronized long getDeviceGeneration(String userId, String deviceId) {
            return deviceGenerations.getOrDefault(deviceKey(userId, deviceId), 0L);
        }

        @Override
        public synchronized boolean saveForDeviceGeneration(
                SessionPrincipal session,
                long expectedGeneration,
                long ttlMs) {
            String deviceKey = deviceKey(session.getUserId(), session.getDeviceId());
            long current = deviceGenerations.getOrDefault(deviceKey, 0L);
            if (current > expectedGeneration) {
                return false;
            }
            save(session, ttlMs);
            return true;
        }

        @Override
        public synchronized DeviceRevocationSnapshot advanceDeviceGeneration(
                String userId,
                String deviceId,
                long generationTtlMs) {
            String deviceKey = deviceKey(userId, deviceId);
            long nextGeneration = deviceGenerations.getOrDefault(deviceKey, 0L) + 1L;
            deviceGenerations.put(deviceKey, nextGeneration);
            Set<String> ids = deviceSessions.getOrDefault(deviceKey, Set.of());
            return new DeviceRevocationSnapshot(nextGeneration, new ArrayList<>(ids));
        }

        @Override
        public synchronized void removeDeviceSessionIndex(String userId, String deviceId, String sessionId) {
            String deviceKey = deviceKey(userId, deviceId);
            Set<String> ids = deviceSessions.get(deviceKey);
            if (ids != null) {
                ids.remove(sessionId);
            }
        }

        private static String deviceKey(String userId, String deviceId) {
            return userId + ":" + deviceId;
        }

        private static SessionPrincipal copySession(SessionPrincipal src) {
            if (src == null) {
                return null;
            }
            SessionPrincipal copy = new SessionPrincipal();
            copy.setUserId(src.getUserId());
            copy.setTenantId(src.getTenantId());
            copy.setSessionId(src.getSessionId());
            copy.setDeviceId(src.getDeviceId());
            copy.setPlatform(src.getPlatform());
            copy.setClientVersion(src.getClientVersion());
            copy.setTokenVersion(src.getTokenVersion());
            copy.setPermissionVersion(src.getPermissionVersion());
            copy.setPasswordVersion(src.getPasswordVersion());
            copy.setStatus(src.getStatus());
            copy.setLoginAt(src.getLoginAt());
            copy.setLastActiveAt(src.getLastActiveAt());
            copy.setRefreshTokenFamilyId(src.getRefreshTokenFamilyId());
            copy.setRefreshTokenExpireAt(src.getRefreshTokenExpireAt());
            copy.setDeviceGeneration(src.getDeviceGeneration());
            return copy;
        }
    }

    public static final class InMemoryRefreshTokenStateStore implements RefreshTokenStateStore {

        private static final class Family {
            final String familyId;
            final String sessionId;
            final long expiresAt;
            String currentToken;
            long generation;
            boolean revoked;

            Family(String familyId, String sessionId, String token, long expiresAt) {
                this.familyId = familyId;
                this.sessionId = sessionId;
                this.currentToken = token;
                this.expiresAt = expiresAt;
                this.generation = 1L;
            }
        }

        private final Map<String, Family> families = new ConcurrentHashMap<>();
        private final Map<String, String> tokenToFamily = new ConcurrentHashMap<>();

        @Override
        public synchronized IssuedToken createFamily(String sessionId, long ttlMs, long nowMillis) {
            String familyId = "fam_" + UUID.randomUUID().toString().replace("-", "");
            String token = "rt_" + UUID.randomUUID().toString().replace("-", "");
            long expiresAt = nowMillis + ttlMs;
            Family family = new Family(familyId, sessionId, token, expiresAt);
            families.put(familyId, family);
            tokenToFamily.put(token, familyId);
            return new IssuedToken(familyId, token, sessionId, expiresAt);
        }

        @Override
        public synchronized Inspection inspect(String refreshToken, long nowMillis) {
            String familyId = tokenToFamily.get(refreshToken);
            if (familyId == null) {
                return new Inspection(TokenStatus.INVALID, null, null, 0L);
            }
            Family family = families.get(familyId);
            if (family == null || nowMillis >= family.expiresAt) {
                return new Inspection(TokenStatus.INVALID, familyId, family == null ? null : family.sessionId, 0L);
            }
            if (family.revoked) {
                return new Inspection(TokenStatus.REVOKED, familyId, family.sessionId, family.expiresAt);
            }
            if (!refreshToken.equals(family.currentToken)) {
                return new Inspection(TokenStatus.REUSED, familyId, family.sessionId, family.expiresAt);
            }
            return new Inspection(TokenStatus.CURRENT, familyId, family.sessionId, family.expiresAt);
        }

        @Override
        public synchronized Rotation rotate(String refreshToken, long nowMillis) {
            String familyId = tokenToFamily.get(refreshToken);
            if (familyId == null) {
                return new Rotation(RotationStatus.INVALID, null, null, null, 0L, 0L);
            }
            Family family = families.get(familyId);
            if (family == null || nowMillis >= family.expiresAt) {
                return new Rotation(RotationStatus.INVALID, familyId, family == null ? null : family.sessionId, null, 0L, 0L);
            }
            if (family.revoked) {
                return new Rotation(RotationStatus.REVOKED, familyId, family.sessionId, null, family.expiresAt, family.generation);
            }
            if (!refreshToken.equals(family.currentToken)) {
                family.revoked = true;
                return new Rotation(RotationStatus.REUSED, familyId, family.sessionId, null, family.expiresAt, family.generation);
            }
            String nextToken = "rt_" + UUID.randomUUID().toString().replace("-", "");
            family.currentToken = nextToken;
            family.generation++;
            tokenToFamily.put(nextToken, familyId);
            return new Rotation(RotationStatus.ROTATED, familyId, family.sessionId, nextToken, family.expiresAt, family.generation);
        }

        @Override
        public synchronized void revokeFamily(String familyId) {
            if (familyId == null) {
                return;
            }
            Family family = families.get(familyId);
            if (family != null) {
                family.revoked = true;
            }
        }
    }
}
