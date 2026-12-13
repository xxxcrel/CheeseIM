package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.protocol.ProtoEnvelopeMapper;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.postoffice.config.NodeIdentityProvider;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.dedup.DeliveryDedupStore;
import com.cheeseocean.im.postoffice.kickoff.NodeCommandPublisher;
import com.cheeseocean.im.common.core.store.login.LoginLease;
import com.cheeseocean.im.common.core.store.login.LoginLeaseClaim;
import com.cheeseocean.im.common.core.store.login.LoginLeaseRenewal;
import com.cheeseocean.im.common.core.store.login.LoginLeaseStore;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/**
 * 网关连接管理器：维护本地连接索引、多端登录冲突处理与在线下行写入。
 *
 * @author xxxcrel
 */
@Component
public class ConnectionManager {

    private static final Logger logger = CommonLoggers.POSTOFFICE;

    /** 用户维度分片锁数量，避免重连风暴下同分片锁争用。 */
    static final int USER_LOCK_SHARDS = 1024;

    /** 未认证连接按 connectionId 分片加锁，保护 pending 索引。 */
    static final int CONNECTION_LOCK_SHARDS = 1024;

    private final OnlineRouteService onlineRouteService;

    /**
     * 投递去重存储。
     * 生产环境由 {@link com.cheeseocean.im.postoffice.dedup.RedisDeliveryDedupStore} 提供基于 Redis 的跨节点 claim/commit/abort 与 TTL 清理；
     * 未注入时退回 NO-OP 直接放行。
     */
    private final DeliveryDedupStore deliveryDedupStore;

    private final NodeIdentityProvider nodeIdentityProvider;
    private final int maxConnections;
    private final int maxConnectionsPerUser;
    private final boolean loginLeaseEnforced;
    private final LoginLeaseStore loginLeaseStore;
    private final NodeCommandPublisher nodeCommandPublisher;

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
    private final AtomicLong rejectedConnectionCount = new AtomicLong(0);
    private final AtomicLong unwritableWriteCount = new AtomicLong(0);

    private final ReentrantLock[] userLocks = createLocks(USER_LOCK_SHARDS);

    private final ReentrantLock[] connectionLocks = createLocks(CONNECTION_LOCK_SHARDS);

    /** 当前生效的多端登录冲突策略。 */
    private MultiLoginStrategy multiLoginStrategy = MultiLoginStrategy.SAME_TERMINAL_KICK;

    /** 连接空闲超时时间（毫秒）。 */
    private long connectionTimeoutMs = 5 * 60 * 1000;

    /** 定时超时清理与连接指标上报调度器。 */
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);

    /** 连接关闭清理可能访问 Redis，必须与 Netty EventLoop 隔离；支持按核数扩容以承接重连风暴。 */
    private final ThreadPoolExecutor connectionCleanupExecutor;

    public ConnectionManager(
            ObjectProvider<OnlineRouteService> onlineRouteServiceProvider,
            ObjectProvider<DeliveryDedupStore> deliveryDedupStoreProvider,
            NodeIdentityProvider nodeIdentityProvider,
            ServerProperties serverProperties,
            ObjectProvider<LoginLeaseStore> loginLeaseStoreProvider,
            ObjectProvider<NodeCommandPublisher> nodeCommandPublisherProvider) {
        this.onlineRouteService = onlineRouteServiceProvider.getIfAvailable();
        this.deliveryDedupStore = deliveryDedupStoreProvider.getIfAvailable();
        this.nodeIdentityProvider = nodeIdentityProvider;
        ServerProperties.ConnectionConfig config = serverProperties.getConnection();
        this.multiLoginStrategy = resolveMultiLoginStrategy(config.getMultiLoginStrategy());
        this.connectionTimeoutMs = Math.max(1_000L, config.getTimeoutMs());
        this.maxConnections = Math.max(1, config.getMaxConnections());
        this.maxConnectionsPerUser = Math.max(1, config.getMaxConnectionsPerUser());
        int cleanupThreads = config.getActualCleanupThreads();
        int cleanupQueueCapacity = Math.max(1, config.getCleanupQueueCapacity());
        this.connectionCleanupExecutor = new ThreadPoolExecutor(
                cleanupThreads,
                cleanupThreads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(cleanupQueueCapacity),
                new java.util.concurrent.ThreadFactory() {
                    private final java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger();
                    @Override
                    public Thread newThread(Runnable runnable) {
                        Thread thread = new Thread(runnable, "postoffice-connection-cleanup-" + seq.incrementAndGet());
                        thread.setDaemon(true);
                        return thread;
                    }
                },
                new ThreadPoolExecutor.AbortPolicy());
        this.loginLeaseEnforced = serverProperties.getLoginLease().isEnforce();
        this.loginLeaseStore = loginLeaseStoreProvider.getIfAvailable();
        this.nodeCommandPublisher = nodeCommandPublisherProvider.getIfAvailable();
        if (loginLeaseEnforced && loginLeaseStore == null) {
            throw new IllegalStateException("login lease enforce requires Redis LoginLeaseStore");
        }
    }

    @PostConstruct
    public void init() {
        scheduler.scheduleAtFixedRate(this::cleanupTimeoutConnections, 1, 1, TimeUnit.MINUTES);
        scheduler.scheduleAtFixedRate(this::updateStatistics, 30, 30, TimeUnit.SECONDS);

        logger.info("ConnectionManager initialized, multiLoginStrategy={}, timeoutMs={}, maxConnections={}, maxConnectionsPerUser={}",
                multiLoginStrategy.getName(), connectionTimeoutMs, maxConnections, maxConnectionsPerUser);
    }

    /**
     * 注册未认证连接，仅建立 connectionId 和 channel 的索引。
     */
    public boolean registerPendingConnection(UserConnection connection) {
        ReentrantLock lock = connectionLock(connection == null ? null : connection.getConnectionID());
        lock.lock();
        try {
            String connectionID = connection.getConnectionID();
            if (connectionID == null || connection.getChannel() == null) {
                logger.warn("Pending connection is missing required fields: connectionID={}, channel={}",
                        connectionID, connection.getChannel());
                return false;
            }

            UserConnection existing = connectionMap.get(connectionID);
            if (existing != null && existing != connection) {
                logger.warn("Pending connection already exists: {}", connectionID);
                return false;
            }
            if (existing == connection) {
                return true;
            }
            if (!tryAcquireConnectionSlot()) {
                rejectedConnectionCount.incrementAndGet();
                logger.warn("Node connection limit reached: maxConnections={}, remoteAddress={}",
                        maxConnections, connection.getChannel().remoteAddress());
                return false;
            }

            try {
                connectionMap.put(connectionID, connection);
                channelConnectionMap.put(connection.getChannel(), connectionID);
            } catch (RuntimeException exception) {
                totalConnectionCount.decrementAndGet();
                throw exception;
            }

            logger.debug("Pending connection registered: connectionID={}, remoteAddress={}",
                    connectionID, connection.getChannel().remoteAddress());
            return true;
        } catch (Exception e) {
            logger.error("Failed to register pending connection: {}",
                    connection == null ? null : connection.getConnectionID(), e);
            return false;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 将仍存活的同一 pending 连接提升为认证连接。
     *
     * <p>所有远端 Redis 操作（登录租约抢占、在线路由注册、跨节点踢线）均在分片锁外执行，
     * 防止重连风暴或 Redis 抖动反向阻塞 Netty EventLoop 的 {@link #registerPendingConnection}。</p>
     */
    public boolean addConnection(UserConnection connection, SessionPrincipal session) {
        if (connection == null || connection.getConnectionID() == null || session == null
                || session.getUserId() == null || session.getUserId().isBlank()
                || session.getSessionId() == null || session.getSessionId().isBlank()) {
            return false;
        }
        String connectionID = connection.getConnectionID();
        String userID = session.getUserId();
        ReentrantLock connectionLock = connectionLock(connectionID);
        ReentrantLock userLock = userLock(userID);

        // 阶段 1：锁内纯内存检查同身份重认证与可提升前置条件。
        boolean needRefreshRoute = false;
        boolean reauthHandled = false;
        boolean reauthAccepted = false;
        LoginLease pendingLease = null;
        connectionLock.lock();
        userLock.lock();
        try {
            UserConnection existingConnection = connectionMap.get(connectionID);
            if (existingConnection != connection || !connection.isActive()
                    || connection.getStatus() == UserConnection.STATUS_DISCONNECTED) {
                logger.warn("Connection no longer promotable: {}", connectionID);
                return false;
            }
            ConnectionContext context = connection.getContext();
            if (connection.isAuthenticated()) {
                reauthHandled = true;
                boolean sameIdentity = context != null && context.isAuthenticated()
                        && Objects.equals(connection.getUserID(), session.getUserId())
                        && Objects.equals(connection.getDeviceId(), session.getDeviceId())
                        && Objects.equals(connection.getPlatform(), session.getPlatform());
                if (sameIdentity) {
                    String oldSessionId = connection.getSessionId();
                    String newSessionId = session.getSessionId();
                    if (!Objects.equals(oldSessionId, newSessionId)) {
                        if (oldSessionId != null && !oldSessionId.isBlank()) {
                            removeIndex(sessionConnectionMap, oldSessionId, connectionID);
                        }
                        sessionConnectionMap.computeIfAbsent(newSessionId, k -> ConcurrentHashMap.newKeySet())
                                .add(connectionID);
                        connection.setSessionId(newSessionId);
                        context.setSessionId(newSessionId);
                        needRefreshRoute = true;
                    }
                    if (session.getLoginAt() != null) {
                        context.setTokenIssuedAtMs(session.getLoginAt());
                    }
                    if (session.getExpiresAt() != null) {
                        context.setTokenExpiresAtMs(session.getExpiresAt());
                    }
                    context.setSessionValidatedAt(System.currentTimeMillis());
                    connection.updateLastActiveTime();
                    reauthAccepted = true;
                }
            } else {
                if ((connection.getStatus() != UserConnection.STATUS_CONNECTING
                        && connection.getStatus() != UserConnection.STATUS_CONNECTED)
                        || (context != null && context.getState() != ConnectionState.PENDING)) {
                    return false;
                }
                if (loginLeaseEnforced) {
                    pendingLease = buildPendingLoginLease(connection, session);
                }
            }
        } finally {
            userLock.unlock();
            connectionLock.unlock();
        }

        if (reauthHandled) {
            if (reauthAccepted && needRefreshRoute) {
                registerOnlineRouteSafely(connection);
            }
            return reauthAccepted;
        }

        // 阶段 2：锁外执行全局登录租约抢占（Redis 单 key Lua 原子保证并发互斥与 generation fencing）。
        List<LoginLease> globallyEvicted = List.of();
        Long claimedGeneration = null;
        if (loginLeaseEnforced) {
            try {
                LoginLeaseClaim claim = loginLeaseStore.claim(
                        pendingLease,
                        multiLoginStrategy.name(),
                        maxConnectionsPerUser);
                if (!claim.accepted()) {
                    rejectedConnectionCount.incrementAndGet();
                    logger.warn("Global per-user connection limit reached: userID={}, maxConnectionsPerUser={}",
                            userID, maxConnectionsPerUser);
                    return false;
                }
                claimedGeneration = claim.generation();
                globallyEvicted = claim.evicted();
            } catch (Exception e) {
                logger.error("Failed to claim global login lease: {}", connectionID, e);
                return false;
            }
        }

        // 阶段 3：锁内纯内存提交身份绑定与本地连接索引（二次校验期间未断连）。
        List<UserConnection> connectionsToKick = List.of();
        boolean added = false;
        connectionLock.lock();
        userLock.lock();
        try {
            UserConnection existingConnection = connectionMap.get(connectionID);
            ConnectionContext context = connection.getContext();
            if (existingConnection != connection || !connection.isActive()
                    || connection.getStatus() == UserConnection.STATUS_DISCONNECTED
                    || connection.isAuthenticated()
                    || (context != null && context.getState() != ConnectionState.PENDING)) {
                logger.warn("Connection closed or state changed during auth promotion: {}", connectionID);
                return false;
            }
            if (claimedGeneration != null) {
                bindIdentityLocked(connection, session);
                connection.setLoginLeaseGeneration(claimedGeneration);
            } else if (!loginLeaseEnforced) {
                List<UserConnection> existingConnections = getUserConnections(userID);
                PlatformType pendingPlatform = PlatformType.fromName(session.getPlatform());
                connection.setPlatformType(pendingPlatform);
                List<UserConnection> kickCandidates = multiLoginStrategy.getConnectionsToKick(
                        connection, existingConnections);
                connectionsToKick = kickCandidates;
                long remainingConnections = existingConnections.stream()
                        .filter(existing -> !kickCandidates.contains(existing))
                        .count();
                if (remainingConnections >= maxConnectionsPerUser) {
                    connection.setPlatformType(null);
                    rejectedConnectionCount.incrementAndGet();
                    logger.warn("Per-user connection limit reached: userID={}, maxConnectionsPerUser={}",
                            userID, maxConnectionsPerUser);
                    return false;
                }
                bindIdentityLocked(connection, session);
            } else {
                bindIdentityLocked(connection, session);
            }

            connectionMap.put(connectionID, connection);
            channelConnectionMap.put(connection.getChannel(), connectionID);
            userConnectionMap.computeIfAbsent(userID, k -> ConcurrentHashMap.newKeySet())
                    .add(connectionID);
            if (connection.getSessionId() != null && !connection.getSessionId().isBlank()) {
                sessionConnectionMap.computeIfAbsent(connection.getSessionId(), k -> ConcurrentHashMap.newKeySet())
                        .add(connectionID);
            }
            String deviceKey = buildDeviceKey(connection.getUserID(), connection.getDeviceId());
            if (deviceKey != null) {
                deviceConnectionMap.computeIfAbsent(deviceKey, k -> ConcurrentHashMap.newKeySet())
                        .add(connectionID);
            }
            if (getUserConnections(userID).size() == 1) {
                onlineUserCount.incrementAndGet();
            }
            connection.setAuthenticated("im-token");
            added = true;
            logger.debug("Connection added: userID={}, connectionID={}, platform={}, total={}",
                    userID, connectionID, connection.getPlatformName(), totalConnectionCount.get());
        } catch (Exception e) {
            logger.error("Failed to add connection: {}", connectionID, e);
            if (connectionMap.get(connectionID) == connection) {
                removeConnectionLocalLocked(connectionID);
            }
            return false;
        } finally {
            userLock.unlock();
            connectionLock.unlock();
            if (claimedGeneration != null && !added) {
                releaseLoginLeaseByValues(
                        Objects.toString(session.getTenantId(), "default"),
                        userID,
                        connectionID,
                        claimedGeneration);
            }
        }

        // 阶段 4：锁外执行在线路由注册与跨节点/本地踢线；注册期间若连接已关闭则按 connectionId fencing 回收。
        if (!registerOnlineRouteSafely(connection)) {
            removeConnection(connectionID);
            return false;
        }
        if (loginLeaseEnforced && globallyEvicted != null && !globallyEvicted.isEmpty()) {
            // Redis claimLua 已按 generation 隔离旧租约；跨节点踢线异步派发，防止死节点阻断 10 万重连用户。
            List<LoginLease> evictedSnapshot = List.copyOf(globallyEvicted);
            try {
                connectionCleanupExecutor.execute(() -> {
                    if (!dispatchEvictedConnections(evictedSnapshot)) {
                        logger.warn("Global login victim async dispatch had failures; fenced by lease generation: userID={}, connectionID={}",
                                connection.getUserID(), connectionID);
                    }
                });
            } catch (RuntimeException rejected) {
                logger.warn("Failed to enqueue async login victim dispatch; fenced by lease generation: userID={}, connectionID={}",
                        connection.getUserID(), connectionID, rejected);
            }
        }
        for (UserConnection connToKick : connectionsToKick) {
            kickConnection(connToKick, "新设备登录，当前连接被踢下线");
        }
        return true;
    }

    private LoginLease buildPendingLoginLease(UserConnection connection, SessionPrincipal session) {
        PlatformType platformType = PlatformType.fromName(session.getPlatform());
        String deviceId = session.getDeviceId();
        if (deviceId == null || deviceId.isBlank()) {
            deviceId = platformType == null ? null : platformType.getDisplayName().toLowerCase(Locale.ROOT) + "-" + platformType;
        }
        return new LoginLease(
                Objects.toString(session.getTenantId(), "default"),
                session.getUserId(),
                connection.getConnectionID(),
                0L,
                nodeIdentityProvider.getNodeId(),
                deviceId,
                platformType == null ? PlatformType.UNKNOWN.getCode() : platformType.getCode(),
                platformClass(platformType),
                session.getSessionId(),
                0L);
    }

    private boolean registerOnlineRouteSafely(UserConnection connection) {
        try {
            if (connectionMap.get(connection.getConnectionID()) != connection
                    || !connection.isActive()
                    || connection.getStatus() == UserConnection.STATUS_DISCONNECTED) {
                return false;
            }
            registerOnlineRoute(connection);
            if (connectionMap.get(connection.getConnectionID()) != connection
                    || !connection.isActive()
                    || connection.getStatus() == UserConnection.STATUS_DISCONNECTED) {
                unregisterOnlineRoute(connection);
                return false;
            }
            return true;
        } catch (Exception e) {
            logger.error("Failed to register online route: userID={}, connectionID={}",
                    connection.getUserID(), connection.getConnectionID(), e);
            return false;
        }
    }

    private void releaseLoginLeaseByValues(String tenantId, String userId, String connectionId, long generation) {
        if (!loginLeaseEnforced || loginLeaseStore == null) {
            return;
        }
        try {
            loginLeaseStore.release(new LoginLeaseRenewal(tenantId, userId, connectionId, generation));
        } catch (RuntimeException exception) {
            logger.warn("Failed to release uncommitted login lease; lease will expire by TTL: connectionID={}",
                    connectionId, exception);
        }
    }

    /**
     * 移除连接：仅在分片锁内摘除本地索引与释放容量配额，远端 Redis 路由注销与租约释放在锁外执行，
     * 防止 Redis 抖动放大为同分片所有连接的锁排队雪崩。
     */
    public boolean removeConnection(String connectionID) {
        UserConnection removed = removeConnectionLocal(connectionID);
        if (removed == null) {
            return false;
        }
        cleanupRemoteState(removed);
        return true;
    }

    private UserConnection removeConnectionLocal(String connectionID) {
        ReentrantLock connectionLock = connectionLock(connectionID);
        connectionLock.lock();
        try {
            UserConnection current = connectionMap.get(connectionID);
            if (current == null) {
                return null;
            }
            ReentrantLock userLock = current.getUserID() == null ? null : userLock(current.getUserID());
            if (userLock != null) {
                userLock.lock();
            }
            try {
                return removeConnectionLocalLocked(connectionID);
            } finally {
                if (userLock != null) {
                    userLock.unlock();
                }
            }
        } catch (Exception e) {
            logger.error("Failed to remove connection: {}", connectionID, e);
            return null;
        } finally {
            connectionLock.unlock();
        }
    }

    private UserConnection removeConnectionLocalLocked(String connectionID) {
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

        String deviceKey = buildDeviceKey(connection.getUserID(), connection.getDeviceId());
        if (deviceKey != null) {
            removeIndex(deviceConnectionMap, deviceKey, connectionID);
        }

        totalConnectionCount.decrementAndGet();

        logger.debug("Connection removed: userID={}, connectionID={}, platform={}, total={}",
                userID, connectionID, connection.getPlatformName(), totalConnectionCount.get());

        return connection;
    }

    private void cleanupRemoteState(UserConnection connection) {
        if (connection.getUserID() != null) {
            try {
                unregisterOnlineRoute(connection);
            } catch (Exception exception) {
                logger.warn("Failed to unregister online route after lock release: userID={}, connectionID={}",
                        connection.getUserID(), connection.getConnectionID(), exception);
            }
        }
        try {
            releaseLoginLease(connection);
        } catch (Exception exception) {
            logger.warn("Failed to release login lease after lock release: userID={}, connectionID={}",
                    connection.getUserID(), connection.getConnectionID(), exception);
        }
    }

    public boolean removeConnectionByChannel(Channel channel) {
        String connectionID = channelConnectionMap.get(channel);
        if (connectionID != null) {
            return removeConnection(connectionID);
        }
        return false;
    }

    /**
     * 从 Netty 生命周期回调异步清理连接：优先在无阻塞拿到分片锁时立即摘除本地状态与容量配额，
     * 并将 Redis 路由注销与登录租约释放提交到有界清理池；锁竞争时整段回退异步执行，绝不阻塞 EventLoop。
     */
    public void removeConnectionByChannelAsync(Channel channel) {
        String connectionID = channelConnectionMap.get(channel);
        if (connectionID == null) {
            return;
        }
        LocalDetachResult detach = tryRemoveConnectionLocalNonBlocking(connectionID);
        if (detach.status() == LocalDetachStatus.NOT_FOUND) {
            channelConnectionMap.remove(channel, connectionID);
            return;
        }
        if (detach.status() == LocalDetachStatus.REMOVED) {
            UserConnection removed = detach.connection();
            if (removed.getUserID() == null && removed.getLoginLeaseGeneration() == null) {
                return;
            }
            try {
                connectionCleanupExecutor.execute(() -> cleanupRemoteState(removed));
            } catch (RejectedExecutionException exception) {
                // 清理池过载时本地容量已释放，远端路由与租约由既有 TTL 收敛。
                ImMetrics.gatewayEvent("cleanup_overflow");
                logger.warn("Connection cleanup queue full; remote state left to TTL: connectionID={}", connectionID);
            }
            return;
        }
        try {
            connectionCleanupExecutor.execute(() -> removeConnection(connectionID));
        } catch (RejectedExecutionException exception) {
            // 锁竞争且清理池满时绝不在 EventLoop 阻塞等锁，仅无锁标记关闭并摘除 channel 索引。
            ImMetrics.gatewayEvent("cleanup_overflow");
            channelConnectionMap.remove(channel, connectionID);
            UserConnection current = connectionMap.get(connectionID);
            if (current != null) {
                current.markClosed();
            }
            logger.warn("Connection cleanup queue full under lock contention; remote state left to TTL: connectionID={}",
                    connectionID);
        }
    }

    private LocalDetachResult tryRemoveConnectionLocalNonBlocking(String connectionID) {
        ReentrantLock connectionLock = connectionLock(connectionID);
        if (!connectionLock.tryLock()) {
            return new LocalDetachResult(LocalDetachStatus.LOCK_BUSY, null);
        }
        try {
            UserConnection current = connectionMap.get(connectionID);
            if (current == null) {
                return new LocalDetachResult(LocalDetachStatus.NOT_FOUND, null);
            }
            ReentrantLock userLock = current.getUserID() == null ? null : userLock(current.getUserID());
            if (userLock != null && !userLock.tryLock()) {
                return new LocalDetachResult(LocalDetachStatus.LOCK_BUSY, null);
            }
            try {
                UserConnection removed = removeConnectionLocalLocked(connectionID);
                return removed == null
                        ? new LocalDetachResult(LocalDetachStatus.NOT_FOUND, null)
                        : new LocalDetachResult(LocalDetachStatus.REMOVED, removed);
            } finally {
                if (userLock != null) {
                    userLock.unlock();
                }
            }
        } catch (Exception e) {
            logger.error("Failed to detach connection locally: {}", connectionID, e);
            return new LocalDetachResult(LocalDetachStatus.LOCK_BUSY, null);
        } finally {
            connectionLock.unlock();
        }
    }

    private enum LocalDetachStatus {
        REMOVED,
        NOT_FOUND,
        LOCK_BUSY
    }

    private record LocalDetachResult(LocalDetachStatus status, UserConnection connection) {
    }

    public UserConnection getConnection(String connectionID) {
        return connectionMap.get(connectionID);
    }

    public UserConnection getConnectionByChannel(Channel channel) {
        String connectionID = channelConnectionMap.get(channel);
        return connectionID != null ? connectionMap.get(connectionID) : null;
    }

    public List<UserConnection> getUserConnections(String userID) {
        Set<String> connectionIDs = userConnectionMap.get(userID);
        if (connectionIDs == null || connectionIDs.isEmpty()) {
            return new ArrayList<>();
        }

        return connectionIDs.stream()
                .map(connectionMap::get)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    public List<UserConnection> getSessionConnections(String sessionID) {
        return getIndexedConnections(sessionConnectionMap.get(sessionID));
    }

    public List<UserConnection> getDeviceConnections(String userID, String deviceID) {
        String deviceKey = buildDeviceKey(userID, deviceID);
        return deviceKey == null ? new ArrayList<>() : getIndexedConnections(deviceConnectionMap.get(deviceKey));
    }

    public void kickUserConnections(String userID, String reason) {
        for (UserConnection connection : getUserConnections(userID)) {
            kickConnection(connection, reason);
        }
    }

    public void kickSessionConnections(String sessionID, String reason) {
        for (UserConnection connection : getSessionConnections(sessionID)) {
            kickConnection(connection, reason);
        }
    }

    public void kickDeviceConnections(String userID, String deviceID, String reason) {
        for (UserConnection connection : getDeviceConnections(userID, deviceID)) {
            kickConnection(connection, reason);
        }
    }

    /**
     * 仅踢指定 connectionId；generation 存在时执行 fencing 校验，迟到命令找不到旧连接时保持 NOOP，绝不关闭复用同一目标的新 lease。
     */
    public void kickConnectionById(String connectionId, Long generation, String reason) {
        UserConnection connection = getConnection(connectionId);
        if (connection != null && (generation == null
                || generation.equals(connection.getLoginLeaseGeneration()))) {
            kickConnection(connection, reason);
        }
    }

    public DeliveryDedupStore.Claim claimDelivery(String deliveryId, String userId, String deviceId) {
        if (deliveryDedupStore == null) {
            return DeliveryDedupStore.Claim.acquired("noop", UUID.randomUUID().toString());
        }
        return deliveryDedupStore.claim(deliveryId, userId, deviceId);
    }

    public boolean commitDelivery(DeliveryDedupStore.Claim claim) {
        return deliveryDedupStore == null || deliveryDedupStore.commit(claim);
    }

    public boolean abortDelivery(DeliveryDedupStore.Claim claim) {
        return deliveryDedupStore == null || deliveryDedupStore.abort(claim);
    }

    public java.util.concurrent.CompletableFuture<DeliveryDedupStore.Claim> claimDeliveryAsync(
            String deliveryId, String userId, String deviceId) {
        if (deliveryDedupStore == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(
                    DeliveryDedupStore.Claim.acquired("noop", UUID.randomUUID().toString()));
        }
        return deliveryDedupStore.claimAsync(deliveryId, userId, deviceId);
    }

    public java.util.concurrent.CompletableFuture<Boolean> commitDeliveryAsync(DeliveryDedupStore.Claim claim) {
        if (deliveryDedupStore == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(true);
        }
        return deliveryDedupStore.commitAsync(claim);
    }

    public java.util.concurrent.CompletableFuture<Boolean> abortDeliveryAsync(DeliveryDedupStore.Claim claim) {
        if (deliveryDedupStore == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(true);
        }
        return deliveryDedupStore.abortAsync(claim);
    }

    /**
     * 返回当前连接快照，供节点级 lease 续租等批处理使用；调用方不得修改内部索引。
     */
    public List<UserConnection> snapshotConnections() {
        return List.copyOf(connectionMap.values());
    }

    /**
     * 向指定连接发送强制下线通知、关闭底层 Channel 并清理本地与远端状态。
     */
    public void kickConnection(UserConnection connection, String reason) {
        try {
            sendMessageToConnection(connection, ServerEnvelope.forceLogout("system", reason));

            if (connection.getChannel() != null && connection.getChannel().isActive()) {
                connection.getChannel().close();
            }

            removeConnection(connection.getConnectionID());

            logger.info("Connection kicked: userID={}, connectionID={}, reason={}",
                    connection.getUserID(), connection.getConnectionID(), reason);

        } catch (Exception e) {
            logger.error("Failed to kick connection: {}", connection.getConnectionID(), e);
        }
    }

    public boolean sendMessageToConnection(UserConnection connection, ServerEnvelope envelope) {
        return writeMessageToConnection(connection, envelope) != null;
    }

    /**
     * 发起底层 Channel 写入。
     *
     * <p>返回非空只表示获得了可观察的写入 future；调用方若需要投递终态，必须检查 future，
     * 不能把 writeAndFlush 没有同步抛异常当作成功。</p>
     */
    public ChannelFuture writeMessageToConnection(UserConnection connection, ServerEnvelope envelope) {
        try {
            if (envelope == null || connection == null || connection.getChannel() == null
                    || !connection.getChannel().isActive()) {
                return null;
            }
            if (!connection.getChannel().isWritable()) {
                unwritableWriteCount.incrementAndGet();
                ImMetrics.gatewayEvent("outbound_unwritable");
                logger.debug("Closing unwritable channel on outbound write: connectionID={}", connection.getConnectionID());
                connection.getChannel().close();
                return null;
            }

            ChannelFuture writeFuture;
            if ("TCP".equalsIgnoreCase(connection.getProtocol())) {
                writeFuture = connection.getChannel().writeAndFlush(envelope);
            } else {
                byte[] payload = ProtoEnvelopeMapper.toProto(envelope).toByteArray();
                writeFuture = connection.getChannel().writeAndFlush(new BinaryWebSocketFrame(
                        connection.getChannel().alloc().buffer(payload.length).writeBytes(payload)));
            }
            writeFuture.addListener(future -> {
                if (future.isSuccess()) {
                    connection.incrementSendMsg();
                }
            });
            return writeFuture;

        } catch (Exception e) {
            logger.error("Failed to send message to connection: {}", connection.getConnectionID(), e);
            return null;
        }
    }

    private void cleanupTimeoutConnections() {
        try {
            List<UserConnection> timeoutConnections = new ArrayList<>();
            for (UserConnection conn : connectionMap.values()) {
                if (conn != null && conn.isTimeout(connectionTimeoutMs)) {
                    timeoutConnections.add(conn);
                }
            }
            if (timeoutConnections.isEmpty()) {
                return;
            }
            int dispatched = 0;
            for (UserConnection connection : timeoutConnections) {
                String connectionID = connection.getConnectionID();
                UserConnection removed = removeConnectionLocal(connectionID);
                if (removed == null) {
                    continue;
                }
                dispatched++;
                Channel channel = removed.getChannel();
                if (channel != null && channel.isActive()) {
                    channel.close();
                }
                if (removed.getUserID() != null || removed.getLoginLeaseGeneration() != null) {
                    try {
                        connectionCleanupExecutor.execute(() -> cleanupRemoteState(removed));
                    } catch (RejectedExecutionException exception) {
                        ImMetrics.gatewayEvent("cleanup_overflow");
                    }
                }
            }
            if (dispatched > 0) {
                logger.info("Dispatched async cleanup for {} timeout connections", dispatched);
            }
        } catch (Exception e) {
            logger.error("Failed to cleanup timeout connections", e);
        }
    }

    private void updateStatistics() {
        try {
            long total = totalConnectionCount.get();
            long onlineUsers = onlineUserCount.get();
            ImMetrics.gatewayConnections("total", total);
            ImMetrics.gatewayConnections("online_users", onlineUsers);
            logger.debug("Connection statistics: totalConnections={}, onlineUsers={}, rejectedConnections={}, unwritableWrites={}",
                    total, onlineUsers,
                    rejectedConnectionCount.get(), unwritableWriteCount.get());
        } catch (Exception e) {
            logger.error("Failed to update statistics", e);
        }
    }

    private void registerOnlineRoute(UserConnection connection) {
        String deviceId = routeDeviceId(connection);
        if (onlineRouteService == null || connection.getUserID() == null || deviceId == null) {
            return;
        }
        RouteSnapshot snapshot = new RouteSnapshot();
        snapshot.setUserId(connection.getUserID());
        snapshot.setConnectionId(connection.getConnectionID());
        snapshot.setSessionId(connection.getSessionId());
        snapshot.setDeviceId(deviceId);
        snapshot.setPlatformId(connection.getPlatformType() == null
                ? null
                : connection.getPlatformType().getCode());
        if (connection.getLoginLeaseGeneration() != null) {
            snapshot.setLoginLeaseVersion(RouteSnapshot.LOGIN_LEASE_VERSION_1);
            snapshot.setLoginLeaseGeneration(connection.getLoginLeaseGeneration());
        }
        snapshot.setGatewayNode(nodeIdentityProvider.getNodeId());
        snapshot.setConnectedAt(connection.getConnectTime());
        snapshot.setHeartbeatAt(connection.getLastActiveTime());
        onlineRouteService.register(snapshot);
    }

    private void unregisterOnlineRoute(UserConnection connection) {
        String deviceId = routeDeviceId(connection);
        if (onlineRouteService == null || connection.getUserID() == null || deviceId == null) {
            return;
        }
        onlineRouteService.unregister(connection.getUserID(), deviceId, connection.getConnectionID());
    }

    public long getOnlineUserCount() {
        return onlineUserCount.get();
    }

    public long getTotalConnectionCount() {
        return totalConnectionCount.get();
    }

    @PreDestroy
    public void destroy() {
        if (loginLeaseEnforced && loginLeaseStore != null) {
            List<LoginLeaseRenewal> renewals = connectionMap.values().stream()
                    .map(this::toRenewal)
                    .filter(Objects::nonNull)
                    .toList();
            int chunkSize = 500;
            for (int start = 0; start < renewals.size(); start += chunkSize) {
                List<LoginLeaseRenewal> slice = renewals.subList(start, Math.min(start + chunkSize, renewals.size()));
                try {
                    loginLeaseStore.releaseBatch(slice);
                } catch (RuntimeException exception) {
                    logger.warn("Failed to release login lease chunk during shutdown; leases will expire by TTL", exception);
                }
            }
        }
        scheduler.shutdown();
        connectionCleanupExecutor.shutdown();
        connectionMap.clear();
        userConnectionMap.clear();
        sessionConnectionMap.clear();
        deviceConnectionMap.clear();
        channelConnectionMap.clear();
        logger.info("ConnectionManager destroyed");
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

    private void bindIdentityLocked(UserConnection connection, SessionPrincipal session) {
        ConnectionContext context = connection.getContext();
        if (context == null) {
            context = new ConnectionContext();
            connection.setContext(context);
        }
        PlatformType platformType = PlatformType.fromName(session.getPlatform());
        context.setConnId(connection.getConnectionID());
        context.setUserId(session.getUserId());
        context.setTenantId(session.getTenantId());
        context.setSessionId(session.getSessionId());
        context.setDeviceId(session.getDeviceId());
        context.setPlatformCode(platformType);
        context.setClientVersion(session.getClientVersion());
        context.setTokenVersion(session.getTokenVersion());
        context.setConnectedAt(connection.getConnectTime());
        context.setLastHeartbeatAt(connection.getLastActiveTime());
        context.setTokenIssuedAtMs(session.getLoginAt() == null ? 0L : session.getLoginAt());
        context.setTokenExpiresAtMs(session.getExpiresAt() == null ? 0L : session.getExpiresAt());
        // IM Token 刚完成本地验签与撤销检查，首条命令复用默认 60 秒本地租约。
        context.setSessionValidatedAt(System.currentTimeMillis());
        connection.setUserID(session.getUserId());
        connection.setTokenVersion(session.getTokenVersion());
        connection.setDeviceId(session.getDeviceId());
        connection.setPlatformType(platformType);
        connection.setSessionId(session.getSessionId());
        connection.setTenantId(session.getTenantId());
        connection.setPlatform(session.getPlatform());
    }

    private MultiLoginStrategy resolveMultiLoginStrategy(String configured) {
        if (configured == null || configured.isBlank()) {
            return MultiLoginStrategy.SAME_TERMINAL_KICK;
        }
        try {
            return MultiLoginStrategy.valueOf(configured.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("Unknown multi login strategy: " + configured, exception);
        }
    }

    private LoginLease toLoginLease(UserConnection connection) {
        PlatformType platformType = connection.getPlatformType();
        return new LoginLease(
                Objects.toString(connection.getTenantId(), "default"),
                connection.getUserID(),
                connection.getConnectionID(),
                0L,
                nodeIdentityProvider.getNodeId(),
                routeDeviceId(connection),
                platformType == null ? PlatformType.UNKNOWN.getCode() : platformType.getCode(),
                platformClass(platformType),
                connection.getSessionId(),
                0L);
    }

    private String platformClass(PlatformType platformType) {
        if (platformType == null) {
            return "UNKNOWN";
        }
        if (platformType.isMobile()) {
            return "MOBILE";
        }
        if (platformType.isPc()) {
            return "PC";
        }
        if (platformType.isWeb()) {
            return "WEB";
        }
        return "UNKNOWN";
    }

    private boolean dispatchEvictedConnections(List<LoginLease> evicted) {
        if (evicted == null || evicted.isEmpty()) {
            return true;
        }
        List<LoginLease> remoteVictims = new ArrayList<>();
        for (LoginLease victim : evicted) {
            if (nodeIdentityProvider.getNodeId().equals(victim.gatewayNode())) {
                kickConnectionById(victim.connectionId(), victim.generation(), "新连接取得全局登录租约");
            } else {
                remoteVictims.add(victim);
            }
        }
        if (remoteVictims.isEmpty()) {
            return true;
        }
        if (nodeCommandPublisher == null) {
            return false;
        }
        if (remoteVictims.size() == 1) {
            LoginLease victim = remoteVictims.get(0);
            return nodeCommandPublisher.publishKickoff(victim.gatewayNode(), buildKickoffCommand(victim));
        }
        List<java.util.concurrent.CompletableFuture<Boolean>> futures = new ArrayList<>(remoteVictims.size());
        for (LoginLease victim : remoteVictims) {
            futures.add(nodeCommandPublisher.publishKickoffAsync(victim.gatewayNode(), buildKickoffCommand(victim)));
        }
        boolean allDelivered = true;
        for (java.util.concurrent.CompletableFuture<Boolean> future : futures) {
            try {
                if (!Boolean.TRUE.equals(future.get(2_000L, TimeUnit.MILLISECONDS))) {
                    allDelivered = false;
                }
            } catch (Exception exception) {
                logger.warn("Remote kickoff dispatch timed out or failed", exception);
                allDelivered = false;
            }
        }
        return allDelivered;
    }

    private static com.cheeseocean.im.common.api.dto.user.KickoffCommand buildKickoffCommand(LoginLease victim) {
        com.cheeseocean.im.common.api.dto.user.KickoffCommand command =
                new com.cheeseocean.im.common.api.dto.user.KickoffCommand();
        command.setUserId(victim.userId());
        command.setSessionId(victim.sessionId());
        command.setDeviceId(victim.deviceId());
        command.setConnectionId(victim.connectionId());
        command.setLoginLeaseGeneration(victim.generation());
        command.setReason("新连接取得全局登录租约");
        return command;
    }

    private void releaseLoginLease(UserConnection connection) {
        LoginLeaseRenewal renewal = toRenewal(connection);
        if (!loginLeaseEnforced || loginLeaseStore == null || renewal == null) {
            return;
        }
        try {
            loginLeaseStore.release(renewal);
        } catch (RuntimeException exception) {
            logger.warn("Failed to release login lease; lease will expire by TTL: connectionID={}",
                    connection.getConnectionID(), exception);
        }
    }

    private LoginLeaseRenewal toRenewal(UserConnection connection) {
        if (connection == null || connection.getLoginLeaseGeneration() == null
                || connection.getUserID() == null || connection.getConnectionID() == null) {
            return null;
        }
        return new LoginLeaseRenewal(
                Objects.toString(connection.getTenantId(), "default"),
                connection.getUserID(),
                connection.getConnectionID(),
                connection.getLoginLeaseGeneration());
    }

    private List<UserConnection> getIndexedConnections(Set<String> connectionIDs) {
        if (connectionIDs == null || connectionIDs.isEmpty()) {
            return new ArrayList<>();
        }
        return connectionIDs.stream()
                .map(connectionMap::get)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    private void removeIndex(Map<String, Set<String>> indexMap, String key, String connectionID) {
        Set<String> ids = indexMap.get(key);
        if (ids == null) {
            return;
        }
        ids.remove(connectionID);
        if (ids.isEmpty()) {
            indexMap.remove(key);
        }
    }

    private String buildDeviceKey(String userID, String deviceID) {
        if (userID == null || userID.isBlank() || deviceID == null || deviceID.isBlank()) {
            return null;
        }
        return userID + ":" + deviceID;
    }

    public static String routeDeviceId(UserConnection connection) {
        if (connection == null) {
            return null;
        }
        if (connection.getDeviceId() != null && !connection.getDeviceId().isBlank()) {
            return connection.getDeviceId();
        }
        if (connection.getPlatformType() == null) {
            return null;
        }
        return connection.getPlatformName().toLowerCase() + "-" + connection.getPlatformType();
    }

    private static ReentrantLock[] createLocks(int shardCount) {
        ReentrantLock[] locks = new ReentrantLock[shardCount];
        for (int i = 0; i < shardCount; i++) {
            locks[i] = new ReentrantLock();
        }
        return locks;
    }

    private ReentrantLock userLock(String userID) {
        return lockFor(userLocks, userID);
    }

    private ReentrantLock connectionLock(String connectionID) {
        return lockFor(connectionLocks, connectionID);
    }

    private ReentrantLock lockFor(ReentrantLock[] locks, String key) {
        int hash = key == null ? 0 : key.hashCode();
        return locks[Math.floorMod(hash, locks.length)];
    }
}
