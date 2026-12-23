package com.cheeseocean.im.postoffice.connection;

import io.netty.channel.Channel;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;

/**
 * 网关节点本地连接索引与分片锁注册表。
 *
 * <p>仅负责纯内存索引维护、节点连接配额计数与分片锁寻址，不执行任何 Redis 或网络 I/O；
 * 锁顺序约定统一为 {@code connectionLock -> userLock}，防止多连接并发注册/摘除产生死锁。</p>
 *
 * @author xxxcrel
 */
public class LocalConnectionRegistry {

    /** 用户维度分片锁数量，避免重连风暴下同分片锁争用。 */
    static final int USER_LOCK_SHARDS = 1024;

    /** 未认证连接按 connectionId 分片加锁，保护 pending 索引。 */
    static final int CONNECTION_LOCK_SHARDS = 1024;

    private final IntSupplier maxConnectionsSupplier;

    /** connectionId -> 连接元数据。 */
    private final Map<String, UserConnection> connectionMap = new ConcurrentHashMap<>();

    /** userId -> 活跃连接 ID 集合。 */
    private final Map<String, Set<String>> userConnectionMap = new ConcurrentHashMap<>();

    /** sessionId -> 已认证活跃连接 ID 集合。 */
    private final Map<String, Set<String>> sessionConnectionMap = new ConcurrentHashMap<>();

    /** userId:deviceId -> 已认证活跃连接 ID 集合。 */
    private final Map<String, Set<String>> deviceConnectionMap = new ConcurrentHashMap<>();

    /** Netty 通道 -> 连接 ID 映射。 */
    private final Map<Channel, String> channelConnectionMap = new ConcurrentHashMap<>();

    /** 当前在线去重用户数。 */
    private final AtomicLong onlineUserCount = new AtomicLong(0);

    /** 当前活跃连接总数。 */
    private final AtomicLong totalConnectionCount = new AtomicLong(0);

    private final ReentrantLock[] userLocks = createLocks(USER_LOCK_SHARDS);
    private final ReentrantLock[] connectionLocks = createLocks(CONNECTION_LOCK_SHARDS);

    public LocalConnectionRegistry(int maxConnections) {
        this(() -> Math.max(1, maxConnections));
    }

    public LocalConnectionRegistry(IntSupplier maxConnectionsSupplier) {
        this.maxConnectionsSupplier = maxConnectionsSupplier == null
                ? () -> 1
                : maxConnectionsSupplier;
    }

    /** 本地待认证连接注册结果（本地状态枚举，不作为持久化或 wire code）。 */
    public enum PendingRegisterResult {
        REGISTERED,
        ALREADY_REGISTERED,
        DUPLICATE_ID,
        LIMIT_REACHED
    }

    /** 本地连接摘除结果状态（本地状态枚举，不作为持久化或 wire code）。 */
    public enum LocalDetachStatus {
        REMOVED,
        NOT_FOUND,
        LOCK_BUSY
    }

    public record LocalDetachResult(LocalDetachStatus status, UserConnection connection) {
    }

    public ReentrantLock userLock(String userId) {
        return lockFor(userLocks, userId);
    }

    public ReentrantLock connectionLock(String connectionId) {
        return lockFor(connectionLocks, connectionId);
    }

    /**
     * 注册未认证连接的 connectionId 与 Channel 索引，并在容量上限内原子预占连接槽位。
     */
    public PendingRegisterResult registerPending(UserConnection connection) {
        String connectionId = connection.getConnectionId();
        ReentrantLock lock = connectionLock(connectionId);
        lock.lock();
        try {
            UserConnection existing = connectionMap.get(connectionId);
            if (existing != null && existing != connection) {
                return PendingRegisterResult.DUPLICATE_ID;
            }
            if (existing == connection) {
                return PendingRegisterResult.ALREADY_REGISTERED;
            }
            if (!tryAcquireConnectionSlot()) {
                return PendingRegisterResult.LIMIT_REACHED;
            }
            try {
                connectionMap.put(connectionId, connection);
                channelConnectionMap.put(connection.getChannel(), connectionId);
                return PendingRegisterResult.REGISTERED;
            } catch (RuntimeException exception) {
                totalConnectionCount.decrementAndGet();
                throw exception;
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 调用方持有 {@code connectionLock -> userLock} 时提交认证后索引。
     */
    public void bindAuthenticatedIndexesLocked(UserConnection connection) {
        String connectionId = connection.getConnectionId();
        String userId = connection.getUserId();
        connectionMap.put(connectionId, connection);
        channelConnectionMap.put(connection.getChannel(), connectionId);
        userConnectionMap.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet())
                .add(connectionId);
        if (connection.getSessionId() != null && !connection.getSessionId().isBlank()) {
            sessionConnectionMap.computeIfAbsent(connection.getSessionId(), k -> ConcurrentHashMap.newKeySet())
                    .add(connectionId);
        }
        String deviceKey = buildDeviceKey(userId, connection.getDeviceId());
        if (deviceKey != null) {
            deviceConnectionMap.computeIfAbsent(deviceKey, k -> ConcurrentHashMap.newKeySet())
                    .add(connectionId);
        }
        if (getUserConnections(userId).size() == 1) {
            onlineUserCount.incrementAndGet();
        }
    }

    /**
     * 调用方持有 {@code connectionLock -> userLock} 时更新同连接重认证后的会话索引。
     */
    public void rebindSessionLocked(String connectionId, String oldSessionId, String newSessionId) {
        if (oldSessionId != null && !oldSessionId.isBlank()) {
            removeIndex(sessionConnectionMap, oldSessionId, connectionId);
        }
        if (newSessionId != null && !newSessionId.isBlank()) {
            sessionConnectionMap.computeIfAbsent(newSessionId, k -> ConcurrentHashMap.newKeySet())
                    .add(connectionId);
        }
    }

    /**
     * 阻塞获取分片锁后摘除连接本地索引并释放连接配额。
     */
    public UserConnection detachLocal(String connectionId) {
        ReentrantLock connLock = connectionLock(connectionId);
        connLock.lock();
        try {
            UserConnection current = connectionMap.get(connectionId);
            if (current == null) {
                return null;
            }
            ReentrantLock uLock = current.getUserId() == null ? null : userLock(current.getUserId());
            if (uLock != null) {
                uLock.lock();
            }
            try {
                return detachLocalLocked(connectionId);
            } finally {
                if (uLock != null) {
                    uLock.unlock();
                }
            }
        } finally {
            connLock.unlock();
        }
    }

    /**
     * 非阻塞尝试获取分片锁并摘除连接本地索引，供 Netty EventLoop 回调使用，绝不阻塞 I/O 线程。
     */
    public LocalDetachResult tryDetachLocalNonBlocking(String connectionId) {
        ReentrantLock connLock = connectionLock(connectionId);
        if (!connLock.tryLock()) {
            return new LocalDetachResult(LocalDetachStatus.LOCK_BUSY, null);
        }
        try {
            UserConnection current = connectionMap.get(connectionId);
            if (current == null) {
                return new LocalDetachResult(LocalDetachStatus.NOT_FOUND, null);
            }
            ReentrantLock uLock = current.getUserId() == null ? null : userLock(current.getUserId());
            if (uLock != null && !uLock.tryLock()) {
                return new LocalDetachResult(LocalDetachStatus.LOCK_BUSY, null);
            }
            try {
                UserConnection removed = detachLocalLocked(connectionId);
                return removed == null
                        ? new LocalDetachResult(LocalDetachStatus.NOT_FOUND, null)
                        : new LocalDetachResult(LocalDetachStatus.REMOVED, removed);
            } finally {
                if (uLock != null) {
                    uLock.unlock();
                }
            }
        } finally {
            connLock.unlock();
        }
    }

    /**
     * 调用方已持有对应分片锁时摘除全部本地索引并递减在线/总连接计数。
     */
    public UserConnection detachLocalLocked(String connectionId) {
        UserConnection connection = connectionMap.remove(connectionId);
        if (connection == null) {
            return null;
        }
        String userId = connection.getUserId();
        connection.markClosed();
        channelConnectionMap.remove(connection.getChannel());

        if (userId != null) {
            Set<String> userConnections = userConnectionMap.get(userId);
            if (userConnections != null) {
                userConnections.remove(connectionId);
                if (userConnections.isEmpty()) {
                    userConnectionMap.remove(userId);
                    onlineUserCount.decrementAndGet();
                }
            }
        }
        if (connection.getSessionId() != null) {
            removeIndex(sessionConnectionMap, connection.getSessionId(), connectionId);
        }
        String deviceKey = buildDeviceKey(userId, connection.getDeviceId());
        if (deviceKey != null) {
            removeIndex(deviceConnectionMap, deviceKey, connectionId);
        }
        totalConnectionCount.decrementAndGet();
        return connection;
    }

    public UserConnection getConnection(String connectionId) {
        return connectionMap.get(connectionId);
    }

    public String getConnectionIdByChannel(Channel channel) {
        return channelConnectionMap.get(channel);
    }

    public void removeChannelMapping(Channel channel, String connectionId) {
        channelConnectionMap.remove(channel, connectionId);
    }

    public UserConnection getConnectionByChannel(Channel channel) {
        String connectionId = channelConnectionMap.get(channel);
        return connectionId != null ? connectionMap.get(connectionId) : null;
    }

    public List<UserConnection> getUserConnections(String userId) {
        return getIndexedConnections(userConnectionMap.get(userId));
    }

    public List<UserConnection> getSessionConnections(String sessionId) {
        return getIndexedConnections(sessionConnectionMap.get(sessionId));
    }

    public List<UserConnection> getDeviceConnections(String userId, String deviceId) {
        String deviceKey = buildDeviceKey(userId, deviceId);
        return deviceKey == null ? new ArrayList<>() : getIndexedConnections(deviceConnectionMap.get(deviceKey));
    }

    public List<UserConnection> snapshotConnections() {
        return List.copyOf(connectionMap.values());
    }

    public Collection<UserConnection> values() {
        return connectionMap.values();
    }

    public long getOnlineUserCount() {
        return onlineUserCount.get();
    }

    public long getTotalConnectionCount() {
        return totalConnectionCount.get();
    }

    public int getMaxConnections() {
        return Math.max(1, maxConnectionsSupplier.getAsInt());
    }

    public void clear() {
        connectionMap.clear();
        userConnectionMap.clear();
        sessionConnectionMap.clear();
        deviceConnectionMap.clear();
        channelConnectionMap.clear();
    }

    private boolean tryAcquireConnectionSlot() {
        int limit = getMaxConnections();
        long current;
        do {
            current = totalConnectionCount.get();
            if (current >= limit) {
                return false;
            }
        } while (!totalConnectionCount.compareAndSet(current, current + 1));
        return true;
    }

    private List<UserConnection> getIndexedConnections(Set<String> connectionIds) {
        if (connectionIds == null || connectionIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<UserConnection> result = new ArrayList<>(connectionIds.size());
        for (String id : connectionIds) {
            UserConnection conn = connectionMap.get(id);
            if (conn != null) {
                result.add(conn);
            }
        }
        return result;
    }

    private static void removeIndex(Map<String, Set<String>> indexMap, String key, String connectionId) {
        Set<String> ids = indexMap.get(key);
        if (ids == null) {
            return;
        }
        ids.remove(connectionId);
        if (ids.isEmpty()) {
            indexMap.remove(key);
        }
    }

    private static String buildDeviceKey(String userId, String deviceId) {
        if (userId == null || userId.isBlank() || deviceId == null || deviceId.isBlank()) {
            return null;
        }
        return userId + ":" + deviceId;
    }

    private static ReentrantLock[] createLocks(int shardCount) {
        ReentrantLock[] locks = new ReentrantLock[shardCount];
        for (int i = 0; i < shardCount; i++) {
            locks[i] = new ReentrantLock();
        }
        return locks;
    }

    private static ReentrantLock lockFor(ReentrantLock[] locks, String key) {
        int hash = key == null ? 0 : key.hashCode();
        return locks[Math.floorMod(hash, locks.length)];
    }
}
