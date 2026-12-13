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

    private final int maxConnections;

    /** connectionId -> 连接元数据。 */
    private final Map<String, UserConnection> connectionMap = new ConcurrentHashMap<>();

    /** userId -> 活跃连接 ID 集合。 */
    private final Map<String, Set<String>> userConnectionMap = new ConcurrentHashMap<>();

    /** sessionId -> 已认证活跃连接 ID 集合。 */
    private final Map<String, Set<String>> sessionConnectionMap = new ConcurrentHashMap<>();

    /** userId:deviceId -> 已认证活跃连接 ID 集合。 */
    private final Map<String, Set<String>> deviceConnectionMap = new ConcurrentHashMap<>();

    /** Netty Channel -> connectionId。 */
    private final Map<Channel, String> channelConnectionMap = new ConcurrentHashMap<>();

    /** 当前在线去重用户数。 */
    private final AtomicLong onlineUserCount = new AtomicLong(0);

    /** 当前活跃连接总数。 */
    private final AtomicLong totalConnectionCount = new AtomicLong(0);

    private final ReentrantLock[] userLocks = createLocks(USER_LOCK_SHARDS);
    private final ReentrantLock[] connectionLocks = createLocks(CONNECTION_LOCK_SHARDS);

    public LocalConnectionRegistry(int maxConnections) {
        this.maxConnections = Math.max(1, maxConnections);
    }

    public enum PendingRegisterResult {
        REGISTERED,
        ALREADY_REGISTERED,
        DUPLICATE_ID,
        LIMIT_REACHED
    }

    public enum LocalDetachStatus {
        REMOVED,
        NOT_FOUND,
        LOCK_BUSY
    }

    public record LocalDetachResult(LocalDetachStatus status, UserConnection connection) {
    }

    public ReentrantLock userLock(String userID) {
        return lockFor(userLocks, userID);
    }

    public ReentrantLock connectionLock(String connectionID) {
        return lockFor(connectionLocks, connectionID);
    }

    /**
     * 注册未认证连接的 connectionId 与 Channel 索引，并在容量上限内原子预占连接槽位。
     */
    public PendingRegisterResult registerPending(UserConnection connection) {
        String connectionID = connection.getConnectionID();
        ReentrantLock lock = connectionLock(connectionID);
        lock.lock();
        try {
            UserConnection existing = connectionMap.get(connectionID);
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
                connectionMap.put(connectionID, connection);
                channelConnectionMap.put(connection.getChannel(), connectionID);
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
        String connectionID = connection.getConnectionID();
        String userID = connection.getUserID();
        connectionMap.put(connectionID, connection);
        channelConnectionMap.put(connection.getChannel(), connectionID);
        userConnectionMap.computeIfAbsent(userID, k -> ConcurrentHashMap.newKeySet())
                .add(connectionID);
        if (connection.getSessionId() != null && !connection.getSessionId().isBlank()) {
            sessionConnectionMap.computeIfAbsent(connection.getSessionId(), k -> ConcurrentHashMap.newKeySet())
                    .add(connectionID);
        }
        String deviceKey = buildDeviceKey(userID, connection.getDeviceId());
        if (deviceKey != null) {
            deviceConnectionMap.computeIfAbsent(deviceKey, k -> ConcurrentHashMap.newKeySet())
                    .add(connectionID);
        }
        if (getUserConnections(userID).size() == 1) {
            onlineUserCount.incrementAndGet();
        }
    }

    /**
     * 调用方持有 {@code connectionLock -> userLock} 时更新同连接重认证后的会话索引。
     */
    public void rebindSessionLocked(String connectionID, String oldSessionId, String newSessionId) {
        if (oldSessionId != null && !oldSessionId.isBlank()) {
            removeIndex(sessionConnectionMap, oldSessionId, connectionID);
        }
        if (newSessionId != null && !newSessionId.isBlank()) {
            sessionConnectionMap.computeIfAbsent(newSessionId, k -> ConcurrentHashMap.newKeySet())
                    .add(connectionID);
        }
    }

    /**
     * 阻塞获取分片锁后摘除连接本地索引并释放连接配额。
     */
    public UserConnection detachLocal(String connectionID) {
        ReentrantLock connLock = connectionLock(connectionID);
        connLock.lock();
        try {
            UserConnection current = connectionMap.get(connectionID);
            if (current == null) {
                return null;
            }
            ReentrantLock uLock = current.getUserID() == null ? null : userLock(current.getUserID());
            if (uLock != null) {
                uLock.lock();
            }
            try {
                return detachLocalLocked(connectionID);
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
    public LocalDetachResult tryDetachLocalNonBlocking(String connectionID) {
        ReentrantLock connLock = connectionLock(connectionID);
        if (!connLock.tryLock()) {
            return new LocalDetachResult(LocalDetachStatus.LOCK_BUSY, null);
        }
        try {
            UserConnection current = connectionMap.get(connectionID);
            if (current == null) {
                return new LocalDetachResult(LocalDetachStatus.NOT_FOUND, null);
            }
            ReentrantLock uLock = current.getUserID() == null ? null : userLock(current.getUserID());
            if (uLock != null && !uLock.tryLock()) {
                return new LocalDetachResult(LocalDetachStatus.LOCK_BUSY, null);
            }
            try {
                UserConnection removed = detachLocalLocked(connectionID);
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
    public UserConnection detachLocalLocked(String connectionID) {
        UserConnection connection = connectionMap.remove(connectionID);
        if (connection == null) {
            return null;
        }
        String userID = connection.getUserID();
        connection.markClosed();
        channelConnectionMap.remove(connection.getChannel());

        if (userID != null) {
            Set<String> userConnections = userConnectionMap.get(userID);
            if (userConnections != null) {
                userConnections.remove(connectionID);
                if (userConnections.isEmpty()) {
                    userConnectionMap.remove(userID);
                    onlineUserCount.decrementAndGet();
                }
            }
        }
        if (connection.getSessionId() != null) {
            removeIndex(sessionConnectionMap, connection.getSessionId(), connectionID);
        }
        String deviceKey = buildDeviceKey(userID, connection.getDeviceId());
        if (deviceKey != null) {
            removeIndex(deviceConnectionMap, deviceKey, connectionID);
        }
        totalConnectionCount.decrementAndGet();
        return connection;
    }

    public UserConnection getConnection(String connectionID) {
        return connectionMap.get(connectionID);
    }

    public String getConnectionIdByChannel(Channel channel) {
        return channelConnectionMap.get(channel);
    }

    public void removeChannelMapping(Channel channel, String connectionID) {
        channelConnectionMap.remove(channel, connectionID);
    }

    public UserConnection getConnectionByChannel(Channel channel) {
        String connectionID = channelConnectionMap.get(channel);
        return connectionID != null ? connectionMap.get(connectionID) : null;
    }

    public List<UserConnection> getUserConnections(String userID) {
        return getIndexedConnections(userConnectionMap.get(userID));
    }

    public List<UserConnection> getSessionConnections(String sessionID) {
        return getIndexedConnections(sessionConnectionMap.get(sessionID));
    }

    public List<UserConnection> getDeviceConnections(String userID, String deviceID) {
        String deviceKey = buildDeviceKey(userID, deviceID);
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
        return maxConnections;
    }

    public void clear() {
        connectionMap.clear();
        userConnectionMap.clear();
        sessionConnectionMap.clear();
        deviceConnectionMap.clear();
        channelConnectionMap.clear();
    }

    private boolean tryAcquireConnectionSlot() {
        long current;
        do {
            current = totalConnectionCount.get();
            if (current >= maxConnections) {
                return false;
            }
        } while (!totalConnectionCount.compareAndSet(current, current + 1));
        return true;
    }

    private List<UserConnection> getIndexedConnections(Set<String> connectionIDs) {
        if (connectionIDs == null || connectionIDs.isEmpty()) {
            return new ArrayList<>();
        }
        List<UserConnection> result = new ArrayList<>(connectionIDs.size());
        for (String id : connectionIDs) {
            UserConnection conn = connectionMap.get(id);
            if (conn != null) {
                result.add(conn);
            }
        }
        return result;
    }

    private static void removeIndex(Map<String, Set<String>> indexMap, String key, String connectionID) {
        Set<String> ids = indexMap.get(key);
        if (ids == null) {
            return;
        }
        ids.remove(connectionID);
        if (ids.isEmpty()) {
            indexMap.remove(key);
        }
    }

    private static String buildDeviceKey(String userID, String deviceID) {
        if (userID == null || userID.isBlank() || deviceID == null || deviceID.isBlank()) {
            return null;
        }
        return userID + ":" + deviceID;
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
