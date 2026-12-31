package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.protocol.ProtoEnvelopeMapper;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.concurrent.DaemonThreadFactory;
import com.cheeseocean.im.common.core.i18n.DisplayMessageResolver;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.store.login.LoginLease;
import com.cheeseocean.im.common.core.store.login.LoginLeaseClaim;
import com.cheeseocean.im.common.core.store.login.LoginLeaseRenewal;
import com.cheeseocean.im.common.core.store.login.LoginLeaseStore;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.common.core.store.route.RouteUnregister;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import com.cheeseocean.im.postoffice.delivery.DeliveryDedupStore;
import com.cheeseocean.im.postoffice.kickoff.NodeCommandPublisher;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 网关连接管理器：编排连接生命周期、全局登录租约与多端踢线、在线路由同步及下行写入。
 * 本地连接索引与分片锁委托给 {@link LocalConnectionRegistry}。
 *
 * @author xxxcrel
 */
@Component
public class ConnectionManager {

    private static final Logger log = CommonLoggers.POSTOFFICE;

    static final int USER_LOCK_SHARDS = LocalConnectionRegistry.USER_LOCK_SHARDS;
    static final int CONNECTION_LOCK_SHARDS = LocalConnectionRegistry.CONNECTION_LOCK_SHARDS;
    private static final int SHUTDOWN_CLEANUP_CHUNK_SIZE = 500;
    private static final long REMOTE_KICKOFF_TIMEOUT_MS = 2_000L;
    private static final Duration CLEANUP_SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);

    private final OnlineRouteService onlineRouteService;

    /**
     * 投递去重存储。
     * 生产环境由 {@link com.cheeseocean.im.postoffice.delivery.LocalDeliveryDedupStore} 提供进程内有界 claim/commit/abort 与过期淘汰；
     * 未注入时退回 NO-OP 直接放行。
     */
    private final DeliveryDedupStore deliveryDedupStore;

    private final NodeIdentityProvider nodeIdentityProvider;
    private final PostOfficeProperties.ConnectionConfig connectionConfig;
    private final boolean loginLeaseEnforced;
    private final LoginLeaseStore loginLeaseStore;
    private final NodeCommandPublisher nodeCommandPublisher;
    private final LocalConnectionRegistry registry;

    private final AtomicLong rejectedConnectionCount = new AtomicLong(0);
    private final AtomicLong unwritableWriteCount = new AtomicLong(0);

    /** 定时超时清理与连接指标上报调度器。 */
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(
            2, new DaemonThreadFactory("postoffice-connection-scheduler-"));

    /** 连接断连后远端路由注销与登录租约释放分片微批清理器，隔离 EventLoop 并限制 Lettuce 连接池并发占用。 */
    private final RemoteConnectionCleanupBatcher cleanupBatcher;

    public ConnectionManager(
            ObjectProvider<OnlineRouteService> onlineRouteServiceProvider,
            ObjectProvider<DeliveryDedupStore> deliveryDedupStoreProvider,
            NodeIdentityProvider nodeIdentityProvider,
            PostOfficeProperties serverProperties,
            ObjectProvider<LoginLeaseStore> loginLeaseStoreProvider,
            ObjectProvider<NodeCommandPublisher> nodeCommandPublisherProvider) {
        this.onlineRouteService = onlineRouteServiceProvider.getIfAvailable();
        this.deliveryDedupStore = deliveryDedupStoreProvider.getIfAvailable();
        this.nodeIdentityProvider = nodeIdentityProvider;
        PostOfficeProperties.ConnectionConfig config = serverProperties.getConnection();
        this.connectionConfig = config;
        // 启动期立即校验配置的策略名合法性，避免非法配置潜伏到首次认证才暴露。
        resolveMultiLoginStrategy(config.getMultiLoginStrategy());
        this.registry = new LocalConnectionRegistry(this::currentMaxConnections);
        this.loginLeaseEnforced = serverProperties.getLoginLease().isEnforce();
        this.loginLeaseStore = loginLeaseStoreProvider.getIfAvailable();
        this.nodeCommandPublisher = nodeCommandPublisherProvider.getIfAvailable();
        if (loginLeaseEnforced && loginLeaseStore == null) {
            throw new IllegalStateException("login lease enforce requires Redis LoginLeaseStore");
        }
        this.cleanupBatcher = new RemoteConnectionCleanupBatcher(
                config.getActualCleanupThreads(),
                Math.max(1, config.getCleanupQueueCapacity()),
                Math.max(1, config.getCleanupBatchSize()),
                Math.max(0L, config.getCleanupLingerMs()),
                this.onlineRouteService,
                this.loginLeaseStore,
                this.loginLeaseEnforced,
                this::detachLocalForCleanup);
    }

    @PostConstruct
    public void init() {
        scheduler.scheduleAtFixedRate(this::cleanupTimeoutConnections, 1, 1, TimeUnit.MINUTES);
        scheduler.scheduleAtFixedRate(this::updateStatistics, 30, 30, TimeUnit.SECONDS);

        log.info("event=connection_manager_initialized multiLoginStrategy={} timeoutMs={} maxConnections={} maxConnectionsPerUser={}",
                currentMultiLoginStrategy().name(),
                currentConnectionTimeoutMs(),
                currentMaxConnections(),
                currentMaxConnectionsPerUser());
    }

    /**
     * 注册未认证连接，仅建立 connectionId 和 channel 的索引。
     */
    public boolean registerPendingConnection(UserConnection connection) {
        if (connection == null || connection.getConnectionId() == null || connection.getChannel() == null) {
            log.warn("event=pending_connection_invalid connectionId={} channel={}",
                    connection == null ? null : connection.getConnectionId(),
                    connection == null ? null : connection.getChannel());
            return false;
        }
        try {
            LocalConnectionRegistry.PendingRegisterResult result = registry.registerPending(connection);
            switch (result) {
                case REGISTERED -> {
                    log.debug("event=pending_connection_registered connectionId={} remote={}",
                            connection.getConnectionId(), connection.getChannel().remoteAddress());
                    return true;
                }
                case ALREADY_REGISTERED -> {
                    return true;
                }
                case DUPLICATE_ID -> {
                    log.warn("event=pending_connection_duplicate connectionId={}", connection.getConnectionId());
                    return false;
                }
                case LIMIT_REACHED -> {
                    rejectedConnectionCount.incrementAndGet();
                    log.warn("event=node_connection_limit_reached maxConnections={} remote={}",
                            currentMaxConnections(), connection.getChannel().remoteAddress());
                    return false;
                }
            }
            return false;
        } catch (Exception e) {
            log.error("event=pending_connection_register_failed connectionId={}", connection.getConnectionId(),
                    SafeLogSanitizer.sanitizeThrowable(e));
            return false;
        }
    }

    /**
     * 将仍存活的同一 pending 连接提升为认证连接。
     *
     * <p>所有远端 Redis 操作（登录租约抢占、在线路由注册、跨节点踢线）均在分片锁外执行，
     * 防止重连风暴或 Redis 抖动反向阻塞 Netty EventLoop 的 {@link #registerPendingConnection}。</p>
     */
    public boolean addConnection(UserConnection connection, SessionPrincipal session) {
        if (connection == null || connection.getConnectionId() == null || session == null
                || session.getUserId() == null || session.getUserId().isBlank()
                || session.getSessionId() == null || session.getSessionId().isBlank()) {
            return false;
        }
        String connectionId = connection.getConnectionId();
        String userId = session.getUserId();
        ReentrantLock connectionLock = registry.connectionLock(connectionId);
        ReentrantLock userLock = registry.userLock(userId);

        // 阶段 1：锁内预检同身份重认证与可提升前置条件。
        PrecheckOutcome precheck = precheckPromotionLocked(connection, session, connectionLock, userLock);
        if (precheck.action() == PrecheckAction.REJECTED) {
            return false;
        }
        if (precheck.action() == PrecheckAction.REAUTH_ACCEPTED) {
            if (precheck.refreshRoute()) {
                registerOnlineRouteSafely(connection);
            }
            return true;
        }

        // 阶段 2：锁外执行全局登录租约抢占（启用全局租约时由 Redis 单 key Lua 原子保证并发互斥与 generation fencing）。
        ClaimOutcome claim = claimLoginLeaseIfEnforced(connectionId, userId, precheck.pendingLease());
        if (!claim.accepted()) {
            return false;
        }

        // 阶段 3：锁内二次确认并提交本地索引；未提交时将本 generation 租约的补偿释放责任显式交回锁外执行。
        CommitOutcome commit = commitPromotionLocked(connection, session, claim.leaseToken(), connectionLock, userLock);
        if (!commit.committed()) {
            releaseLoginLeaseToken(commit.leaseToRelease());
            return false;
        }

        // 阶段 4：锁外注册在线路由并派发跨节点/本地踢线；注册失败或期间断开时按实例与本 generation 回收。
        return finalizePromotion(connection, claim.evicted(), commit.connectionsToKick());
    }

    /** 阶段 1（锁内预检）结果动作。 */
    private enum PrecheckAction {
        REJECTED,
        REAUTH_ACCEPTED,
        PROCEED
    }

    /** 阶段 1（锁内预检）结果，显式区分拒绝、重认证完成与待抢占/提交。 */
    private record PrecheckOutcome(PrecheckAction action, boolean refreshRoute, LoginLease pendingLease) {
        static PrecheckOutcome rejected() {
            return new PrecheckOutcome(PrecheckAction.REJECTED, false, null);
        }

        static PrecheckOutcome reauthAccepted(boolean refreshRoute) {
            return new PrecheckOutcome(PrecheckAction.REAUTH_ACCEPTED, refreshRoute, null);
        }

        static PrecheckOutcome proceed(LoginLease pendingLease) {
            return new PrecheckOutcome(PrecheckAction.PROCEED, false, pendingLease);
        }
    }

    /** 阶段 2（锁外全局登录租约抢占）结果，显式承载本 generation 释放令牌与被驱逐旧租约。 */
    private record ClaimOutcome(boolean accepted, LoginLeaseRenewal leaseToken, List<LoginLease> evicted) {
        static ClaimOutcome skipped() {
            return new ClaimOutcome(true, null, List.of());
        }

        static ClaimOutcome rejected() {
            return new ClaimOutcome(false, null, List.of());
        }

        static ClaimOutcome claimed(LoginLeaseRenewal leaseToken, List<LoginLease> evicted) {
            return new ClaimOutcome(true, leaseToken, evicted == null ? List.of() : List.copyOf(evicted));
        }
    }

    /** 阶段 3（锁内本地提交）结果，失败时通过 {@code leaseToRelease} 明确锁外补偿释放责任。 */
    private record CommitOutcome(
            boolean committed,
            List<UserConnection> connectionsToKick,
            LoginLeaseRenewal leaseToRelease) {
        static CommitOutcome committed(List<UserConnection> connectionsToKick) {
            return new CommitOutcome(true,
                    connectionsToKick == null ? List.of() : List.copyOf(connectionsToKick),
                    null);
        }

        static CommitOutcome aborted(LoginLeaseRenewal leaseToRelease) {
            return new CommitOutcome(false, List.of(), leaseToRelease);
        }
    }

    private PrecheckOutcome precheckPromotionLocked(
            UserConnection connection,
            SessionPrincipal session,
            ReentrantLock connectionLock,
            ReentrantLock userLock) {
        String connectionId = connection.getConnectionId();
        connectionLock.lock();
        userLock.lock();
        try {
            UserConnection existingConnection = registry.getConnection(connectionId);
            if (existingConnection != connection || !connection.isActive() || connection.isClosed()) {
                log.warn("event=connection_not_promotable connectionId={}", connectionId);
                return PrecheckOutcome.rejected();
            }
            if (connection.isAuthenticated()) {
                boolean sameIdentity = Objects.equals(connection.getUserId(), session.getUserId())
                        && Objects.equals(connection.getDeviceId(), session.getDeviceId())
                        && Objects.equals(connection.getPlatform(), session.getPlatform());
                if (!sameIdentity) {
                    return PrecheckOutcome.rejected();
                }
                boolean needRefreshRoute = false;
                String oldSessionId = connection.getSessionId();
                String newSessionId = session.getSessionId();
                if (!Objects.equals(oldSessionId, newSessionId)) {
                    registry.rebindSessionLocked(connectionId, oldSessionId, newSessionId);
                    connection.setSessionId(newSessionId);
                    needRefreshRoute = true;
                }
                if (session.getLoginAt() != null) {
                    connection.setTokenIssuedAtMs(session.getLoginAt());
                }
                if (session.getExpiresAt() != null) {
                    connection.setTokenExpiresAtMs(session.getExpiresAt());
                }
                connection.setSessionValidatedAt(System.currentTimeMillis());
                connection.updateLastActiveTime();
                return PrecheckOutcome.reauthAccepted(needRefreshRoute);
            }
            if (connection.getState() != ConnectionState.PENDING) {
                return PrecheckOutcome.rejected();
            }
            LoginLease pendingLease = loginLeaseEnforced ? buildPendingLoginLease(connection, session) : null;
            return PrecheckOutcome.proceed(pendingLease);
        } finally {
            userLock.unlock();
            connectionLock.unlock();
        }
    }

    private ClaimOutcome claimLoginLeaseIfEnforced(String connectionId, String userId, LoginLease pendingLease) {
        if (!loginLeaseEnforced) {
            return ClaimOutcome.skipped();
        }
        try {
            LoginLeaseClaim claim = loginLeaseStore.claim(
                    pendingLease,
                    currentMultiLoginStrategy().name(),
                    currentMaxConnectionsPerUser());
            if (!claim.accepted()) {
                rejectedConnectionCount.incrementAndGet();
                log.warn("event=global_user_connection_limit_reached userId={} maxConnectionsPerUser={}",
                        userId, currentMaxConnectionsPerUser());
                return ClaimOutcome.rejected();
            }
            LoginLeaseRenewal leaseToken = new LoginLeaseRenewal(
                    pendingLease.tenantId(), userId, connectionId, claim.generation());
            return ClaimOutcome.claimed(leaseToken, claim.evicted());
        } catch (Exception e) {
            log.error("event=global_login_lease_claim_failed connectionId={}", connectionId,
                    SafeLogSanitizer.sanitizeThrowable(e));
            return ClaimOutcome.rejected();
        }
    }

    private CommitOutcome commitPromotionLocked(
            UserConnection connection,
            SessionPrincipal session,
            LoginLeaseRenewal leaseToken,
            ReentrantLock connectionLock,
            ReentrantLock userLock) {
        String connectionId = connection.getConnectionId();
        String userId = session.getUserId();
        List<UserConnection> connectionsToKick = List.of();
        connectionLock.lock();
        userLock.lock();
        try {
            UserConnection existingConnection = registry.getConnection(connectionId);
            if (existingConnection != connection || !connection.isActive()
                    || connection.isClosed() || connection.getState() != ConnectionState.PENDING) {
                log.warn("event=connection_promotion_aborted connectionId={}", connectionId);
                return CommitOutcome.aborted(leaseToken);
            }
            if (leaseToken != null) {
                bindIdentityLocked(connection, session);
                connection.setLoginLeaseGeneration(leaseToken.generation());
            } else if (!loginLeaseEnforced) {
                List<UserConnection> existingConnections = registry.getUserConnections(userId);
                PlatformType pendingPlatform = PlatformType.fromName(session.getPlatform());
                connection.setPlatformType(pendingPlatform);
                List<UserConnection> kickCandidates = currentMultiLoginStrategy().getConnectionsToKick(
                        connection, existingConnections);
                connectionsToKick = kickCandidates;
                long remainingConnections = existingConnections.stream()
                        .filter(existing -> !kickCandidates.contains(existing))
                        .count();
                if (remainingConnections >= currentMaxConnectionsPerUser()) {
                    connection.setPlatformType(null);
                    rejectedConnectionCount.incrementAndGet();
                    log.warn("event=user_connection_limit_reached userId={} maxConnectionsPerUser={}",
                            userId, currentMaxConnectionsPerUser());
                    return CommitOutcome.aborted(null);
                }
                bindIdentityLocked(connection, session);
            } else {
                bindIdentityLocked(connection, session);
            }

            registry.bindAuthenticatedIndexesLocked(connection);
            connection.markAuthenticated();
            log.debug("event=connection_added userId={} connectionId={} platform={} totalConnections={}",
                    userId, connectionId, connection.getPlatformName(), registry.getTotalConnectionCount());
            return CommitOutcome.committed(connectionsToKick);
        } catch (Exception e) {
            log.error("event=connection_add_failed connectionId={}", connectionId, SafeLogSanitizer.sanitizeThrowable(e));
            if (registry.getConnection(connectionId) == connection) {
                registry.detachLocalLocked(connectionId);
            }
            return CommitOutcome.aborted(leaseToken);
        } finally {
            userLock.unlock();
            connectionLock.unlock();
        }
    }

    private boolean finalizePromotion(
            UserConnection connection,
            List<LoginLease> globallyEvicted,
            List<UserConnection> connectionsToKick) {
        String connectionId = connection.getConnectionId();
        if (!registerOnlineRouteSafely(connection)) {
            if (registry.getConnection(connectionId) == connection) {
                removeConnection(connectionId);
            }
            return false;
        }
        dispatchGlobalEvictionsAsync(connection, globallyEvicted);
        for (UserConnection connToKick : connectionsToKick) {
            kickConnection(connToKick, DisplayMessageResolver.defaultResolver().resolve(
                    DisplayMessageResolver.KEY_GATEWAY_KICKED_OTHER_DEVICE,
                    "Your account was signed in on another device"));
        }
        return true;
    }

    private void dispatchGlobalEvictionsAsync(UserConnection connection, List<LoginLease> globallyEvicted) {
        if (!loginLeaseEnforced || globallyEvicted == null || globallyEvicted.isEmpty()) {
            return;
        }
        // Redis claimLua 已按 generation 隔离旧租约；本地旧连接直接踢除，跨节点踢线纯非阻塞异步派发，
        // 不得占用断连批清理工作线程或执行阻塞 future.get()，避免慢节点拖拽断连批清理吞吐。
        String incomingDeviceId = routeDeviceId(connection);
        String userId = connection.getUserId();
        String connectionId = connection.getConnectionId();
        String localNodeId = nodeIdentityProvider.getNodeId();
        for (LoginLease victim : globallyEvicted) {
            if (victim == null) {
                continue;
            }
            boolean sameDevice = incomingDeviceId != null && incomingDeviceId.equals(victim.deviceId());
            String reason = sameDevice ? SILENT_REPLACE_REASON : "新连接取得全局登录租约";
            if (Objects.equals(localNodeId, victim.gatewayNode())) {
                try {
                    kickConnectionById(victim.connectionId(), victim.generation(), reason);
                } catch (Exception exception) {
                    log.warn("event=local_login_victim_kick_failed userId={} connectionId={} victimConnectionId={}",
                            userId, connectionId, victim.connectionId(),
                            SafeLogSanitizer.sanitizeThrowable(exception));
                }
                continue;
            }
            if (nodeCommandPublisher == null) {
                log.warn("event=global_login_victim_dispatch_failed userId={} connectionId={} targetNode={} victimConnectionId={}",
                        userId, connectionId, victim.gatewayNode(), victim.connectionId());
                continue;
            }
            KickoffCommand command = buildKickoffCommand(victim, reason);
            try {
                CompletableFuture<Boolean> future = nodeCommandPublisher.publishKickoffAsync(
                        victim.gatewayNode(), command);
                if (future == null) {
                    log.warn("event=global_login_victim_dispatch_failed userId={} connectionId={} targetNode={} victimConnectionId={}",
                            userId, connectionId, victim.gatewayNode(), victim.connectionId());
                    continue;
                }
                future.orTimeout(REMOTE_KICKOFF_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        .whenComplete((delivered, throwable) -> {
                            if (throwable != null) {
                                log.warn("event=remote_kickoff_dispatch_failed userId={} connectionId={} targetNode={} victimConnectionId={}",
                                        userId, connectionId, victim.gatewayNode(), victim.connectionId(),
                                        SafeLogSanitizer.sanitizeThrowable(throwable));
                            } else if (!Boolean.TRUE.equals(delivered)) {
                                log.warn("event=global_login_victim_dispatch_failed userId={} connectionId={} targetNode={} victimConnectionId={}",
                                        userId, connectionId, victim.gatewayNode(), victim.connectionId());
                            }
                        });
            } catch (RuntimeException exception) {
                log.warn("event=global_login_victim_enqueue_failed userId={} connectionId={} targetNode={} victimConnectionId={}",
                        userId, connectionId, victim.gatewayNode(), victim.connectionId(),
                        SafeLogSanitizer.sanitizeThrowable(exception));
            }
        }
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
                connection.getConnectionId(),
                0L,
                nodeIdentityProvider.getNodeId(),
                deviceId,
                platformType == null ? PlatformType.UNKNOWN.getCode() : platformType.getCode(),
                MultiLoginStrategy.platformClassName(platformType),
                session.getSessionId(),
                0L);
    }

    private boolean registerOnlineRouteSafely(UserConnection connection) {
        try {
            if (registry.getConnection(connection.getConnectionId()) != connection
                    || !connection.isActive()
                    || connection.isClosed()) {
                return false;
            }
            registerOnlineRoute(connection);
            if (registry.getConnection(connection.getConnectionId()) != connection
                    || !connection.isActive()
                    || connection.isClosed()) {
                unregisterOnlineRoute(connection);
                return false;
            }
            return true;
        } catch (Exception e) {
            log.error("event=online_route_register_failed userId={} connectionId={}",
                    connection.getUserId(), connection.getConnectionId(), SafeLogSanitizer.sanitizeThrowable(e));
            return false;
        }
    }

    private void releaseLoginLeaseToken(LoginLeaseRenewal token) {
        if (!loginLeaseEnforced || loginLeaseStore == null || token == null) {
            return;
        }
        try {
            loginLeaseStore.release(token);
        } catch (RuntimeException exception) {
            log.warn("event=uncommitted_login_lease_release_failed connectionId={} generation={}",
                    token.connectionId(), token.generation(), SafeLogSanitizer.sanitizeThrowable(exception));
        }
    }

    /**
     * 移除连接：仅在分片锁内摘除本地索引与释放容量配额，远端 Redis 路由注销与租约释放在锁外执行，
     * 防止 Redis 抖动放大为同分片所有连接的锁排队雪崩。
     */
    public boolean removeConnection(String connectionId) {
        if (deliveryDedupStore != null) {
            deliveryDedupStore.evictConnection(connectionId);
        }
        UserConnection removed = removeConnectionLocal(connectionId);
        if (removed == null) {
            return false;
        }
        cleanupRemoteState(removed);
        return true;
    }

    private UserConnection removeConnectionLocal(String connectionId) {
        try {
            UserConnection removed = registry.detachLocal(connectionId);
            if (removed != null) {
                if (deliveryDedupStore != null) {
                    deliveryDedupStore.evictConnection(connectionId);
                }
                log.debug("event=connection_removed userId={} connectionId={} platform={} totalConnections={}",
                        removed.getUserId(), connectionId, removed.getPlatformName(),
                        registry.getTotalConnectionCount());
            }
            return removed;
        } catch (Exception e) {
            log.error("event=connection_remove_failed connectionId={}", connectionId, SafeLogSanitizer.sanitizeThrowable(e));
            return null;
        }
    }

    private void cleanupRemoteState(UserConnection connection) {
        if (connection.getUserId() != null) {
            try {
                unregisterOnlineRoute(connection);
            } catch (Exception exception) {
                log.warn("event=online_route_unregister_failed userId={} connectionId={}",
                        connection.getUserId(), connection.getConnectionId(),
                        SafeLogSanitizer.sanitizeThrowable(exception));
            }
        }
        try {
            releaseLoginLease(connection);
        } catch (Exception exception) {
            log.warn("event=login_lease_release_failed userId={} connectionId={}",
                    connection.getUserId(), connection.getConnectionId(),
                    SafeLogSanitizer.sanitizeThrowable(exception));
        }
    }

    public boolean removeConnectionByChannel(Channel channel) {
        String connectionId = registry.getConnectionIdByChannel(channel);
        if (connectionId != null) {
            return removeConnection(connectionId);
        }
        return false;
    }

    /**
     * 从 Netty 生命周期回调异步清理连接：优先在无阻塞拿到分片锁时立即摘除本地状态与容量配额，
     * 并将轻量远端清理载荷提交到有界分片批清理器；锁竞争时仅提交 connectionId 延迟摘除，绝不阻塞 EventLoop。
     */
    public void removeConnectionByChannelAsync(Channel channel) {
        String connectionId = registry.getConnectionIdByChannel(channel);
        if (connectionId == null) {
            return;
        }
        LocalConnectionRegistry.LocalDetachResult detach;
        try {
            detach = registry.tryDetachLocalNonBlocking(connectionId);
        } catch (Exception e) {
            log.error("event=connection_local_detach_failed connectionId={}",
                    connectionId, SafeLogSanitizer.sanitizeThrowable(e));
            detach = new LocalConnectionRegistry.LocalDetachResult(
                    LocalConnectionRegistry.LocalDetachStatus.LOCK_BUSY, null);
        }
        if (detach.status() == LocalConnectionRegistry.LocalDetachStatus.NOT_FOUND) {
            registry.removeChannelMapping(channel, connectionId);
            return;
        }
        if (detach.status() == LocalConnectionRegistry.LocalDetachStatus.REMOVED) {
            UserConnection removed = detach.connection();
            if (deliveryDedupStore != null) {
                deliveryDedupStore.evictConnection(connectionId);
            }
            log.debug("event=connection_removed userId={} connectionId={} platform={} totalConnections={}",
                    removed.getUserId(), connectionId, removed.getPlatformName(), registry.getTotalConnectionCount());
            RouteUnregister route = toRouteUnregister(removed);
            LoginLeaseRenewal lease = loginLeaseEnforced ? toRenewal(removed) : null;
            if ((route == null || onlineRouteService == null)
                    && (lease == null || loginLeaseStore == null)) {
                return;
            }
            if (!cleanupBatcher.enqueueDetached(connectionId, route, lease)) {
                // 批清理队列过载时本地容量已释放，远端路由与租约由既有 TTL 收敛。
                ImMetrics.gatewayEvent("cleanup_overflow");
                log.warn("event=connection_cleanup_queue_full connectionId={}", connectionId);
            }
            return;
        }
        if (!cleanupBatcher.enqueueDeferredDetach(connectionId)) {
            // 锁竞争且批清理队列满时绝不在 EventLoop 阻塞等锁，仅无锁标记关闭并摘除 channel 索引与去重环。
            ImMetrics.gatewayEvent("cleanup_overflow");
            registry.removeChannelMapping(channel, connectionId);
            if (deliveryDedupStore != null) {
                deliveryDedupStore.evictConnection(connectionId);
            }
            UserConnection current = registry.getConnection(connectionId);
            if (current != null) {
                current.markClosed();
            }
            log.warn("event=connection_cleanup_queue_full_on_contention connectionId={}",
                    connectionId);
        }
    }

    public UserConnection getConnection(String connectionId) {
        return registry.getConnection(connectionId);
    }

    public UserConnection getConnectionByChannel(Channel channel) {
        return registry.getConnectionByChannel(channel);
    }

    public List<UserConnection> getUserConnections(String userId) {
        return registry.getUserConnections(userId);
    }

    public List<UserConnection> getSessionConnections(String sessionId) {
        return registry.getSessionConnections(sessionId);
    }

    public List<UserConnection> getDeviceConnections(String userId, String deviceId) {
        return registry.getDeviceConnections(userId, deviceId);
    }

    public void kickUserConnections(String userId, String reason) {
        for (UserConnection connection : getUserConnections(userId)) {
            kickConnection(connection, reason);
        }
    }

    public void kickSessionConnections(String sessionId, String reason) {
        for (UserConnection connection : getSessionConnections(sessionId)) {
            kickConnection(connection, reason);
        }
    }

    public void kickDeviceConnections(String userId, String deviceId, String reason) {
        for (UserConnection connection : getDeviceConnections(userId, deviceId)) {
            kickConnection(connection, reason);
        }
    }

    /** 同设备重连静默替换原因标识，不向客户端发送强制下线通知。 */
    public static final String SILENT_REPLACE_REASON = "__SILENT_REPLACE__";

    /**
     * 按连接 ID 踢线：仅踢指定 connectionId；generation 存在时执行 fencing 校验，迟到命令找不到旧连接时保持 NOOP，
     * 绝不关闭复用同一目标的新 lease；当 {@code reason} 为 {@link #SILENT_REPLACE_REASON} 时静默关闭旧连接。
     */
    public void kickConnectionById(String connectionId, Long generation, String reason) {
        UserConnection connection = getConnection(connectionId);
        if (connection != null && (generation == null
                || generation.equals(connection.getLoginLeaseGeneration()))) {
            if (SILENT_REPLACE_REASON.equals(reason)) {
                closeConnectionSilently(connection, "同设备重连静默替换");
            } else {
                kickConnection(connection, reason);
            }
        }
    }

    /**
     * 静默关闭旧连接并清理本地与远端状态（不发送 {@code FORCE_LOGOUT}，避免客户端清空本地 Token）。
     */
    public void closeConnectionSilently(UserConnection connection, String reason) {
        try {
            if (connection.getChannel() != null && connection.getChannel().isActive()) {
                connection.getChannel().close();
            }
            removeConnection(connection.getConnectionId());
            log.info("event=connection_silently_replaced userId={} connectionId={} reason={}",
                    connection.getUserId(), connection.getConnectionId(), SafeLogSanitizer.sanitizeIdentifier(reason));
        } catch (Exception e) {
            log.error("event=connection_silent_close_failed connectionId={}", connection.getConnectionId(),
                    SafeLogSanitizer.sanitizeThrowable(e));
        }
    }

    /**
     * 网关排空停机阶段批量关闭残余连接：先摘除本地索引避免回调重复入队，再关闭活跃通道并按 <=500 分块
     * 批量注销在线路由与释放登录租约，消除十万连接停机时的串行 Redis RTT 风暴。
     */
    public void closeAndBatchCleanup(List<UserConnection> connections) {
        if (connections == null || connections.isEmpty()) {
            return;
        }
        List<RouteUnregister> routesToUnregister = new ArrayList<>();
        List<LoginLeaseRenewal> leasesToRelease = new ArrayList<>();
        for (UserConnection connection : connections) {
            if (connection == null) {
                continue;
            }
            String connectionId = connection.getConnectionId();
            UserConnection removed = connectionId == null ? null : removeConnectionLocal(connectionId);
            try {
                Channel channel = connection.getChannel();
                if (channel != null && channel.isActive()) {
                    channel.close();
                }
            } catch (Exception exception) {
                log.warn("event=batch_shutdown_channel_close_failed connectionId={}",
                        connectionId, SafeLogSanitizer.sanitizeThrowable(exception));
            }
            if (removed == null) {
                continue;
            }
            RouteUnregister route = toRouteUnregister(removed);
            if (route != null) {
                routesToUnregister.add(route);
            }
            if (loginLeaseEnforced) {
                LoginLeaseRenewal renewal = toRenewal(removed);
                if (renewal != null) {
                    leasesToRelease.add(renewal);
                }
            }
        }
        batchCleanupRemoteState(routesToUnregister, leasesToRelease);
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

    public CompletableFuture<DeliveryDedupStore.Claim> claimDeliveryAsync(
            String deliveryId, String userId, String deviceId) {
        if (deliveryDedupStore == null) {
            return CompletableFuture.completedFuture(
                    DeliveryDedupStore.Claim.acquired("noop", UUID.randomUUID().toString()));
        }
        return deliveryDedupStore.claimAsync(deliveryId, userId, deviceId);
    }

    public CompletableFuture<Boolean> commitDeliveryAsync(DeliveryDedupStore.Claim claim) {
        if (deliveryDedupStore == null) {
            return CompletableFuture.completedFuture(true);
        }
        return deliveryDedupStore.commitAsync(claim);
    }

    public CompletableFuture<Boolean> abortDeliveryAsync(DeliveryDedupStore.Claim claim) {
        if (deliveryDedupStore == null) {
            return CompletableFuture.completedFuture(true);
        }
        return deliveryDedupStore.abortAsync(claim);
    }

    /**
     * 返回当前连接快照，供节点级 lease 续租等批处理使用；调用方不得修改内部索引。
     */
    public List<UserConnection> snapshotConnections() {
        return registry.snapshotConnections();
    }

    /**
     * 返回底层活跃连接只读视图，避免十万连接场景下周期扫描产生整表数组拷贝。
     */
    public Collection<UserConnection> activeConnections() {
        return registry.values();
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

            removeConnection(connection.getConnectionId());

            log.info("event=connection_kicked userId={} connectionId={} reason={}",
                    connection.getUserId(), connection.getConnectionId(), SafeLogSanitizer.sanitizeIdentifier(reason));

        } catch (Exception e) {
            log.error("event=connection_kick_failed connectionId={}", connection.getConnectionId(),
                    SafeLogSanitizer.sanitizeThrowable(e));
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
                log.debug("event=outbound_channel_unwritable connectionId={}", connection.getConnectionId());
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
            log.error("event=outbound_write_failed connectionId={}", connection.getConnectionId(),
                    SafeLogSanitizer.sanitizeThrowable(e));
            return null;
        }
    }

    private void cleanupTimeoutConnections() {
        try {
            List<UserConnection> timeoutConnections = new ArrayList<>();
            for (UserConnection conn : registry.values()) {
                if (conn != null && conn.isTimeout(currentConnectionTimeoutMs())) {
                    timeoutConnections.add(conn);
                }
            }
            if (timeoutConnections.isEmpty()) {
                return;
            }
            int dispatched = 0;
            for (UserConnection connection : timeoutConnections) {
                String connectionId = connection.getConnectionId();
                UserConnection removed = removeConnectionLocal(connectionId);
                if (removed == null) {
                    continue;
                }
                dispatched++;
                Channel channel = removed.getChannel();
                if (channel != null && channel.isActive()) {
                    channel.close();
                }
                RouteUnregister route = toRouteUnregister(removed);
                LoginLeaseRenewal lease = loginLeaseEnforced ? toRenewal(removed) : null;
                if ((route != null && onlineRouteService != null)
                        || (lease != null && loginLeaseStore != null)) {
                    if (!cleanupBatcher.enqueueDetached(connectionId, route, lease)) {
                        ImMetrics.gatewayEvent("cleanup_overflow");
                    }
                }
            }
            if (dispatched > 0) {
                log.info("event=timeout_connection_cleanup_dispatched count={}", dispatched);
            }
        } catch (Exception e) {
            log.error("event=timeout_connection_cleanup_failed", SafeLogSanitizer.sanitizeThrowable(e));
        }
    }

    private void updateStatistics() {
        try {
            long total = registry.getTotalConnectionCount();
            long onlineUsers = registry.getOnlineUserCount();
            ImMetrics.gatewayConnections("total", total);
            ImMetrics.gatewayConnections("online_users", onlineUsers);
            log.debug("event=connection_statistics totalConnections={} onlineUsers={} rejectedConnections={} unwritableWrites={}",
                    total, onlineUsers,
                    rejectedConnectionCount.get(), unwritableWriteCount.get());
        } catch (Exception e) {
            log.error("event=connection_statistics_update_failed", SafeLogSanitizer.sanitizeThrowable(e));
        }
    }

    private void registerOnlineRoute(UserConnection connection) {
        String deviceId = routeDeviceId(connection);
        if (onlineRouteService == null || connection.getUserId() == null || deviceId == null) {
            return;
        }
        RouteSnapshot snapshot = new RouteSnapshot();
        snapshot.setUserId(connection.getUserId());
        snapshot.setConnectionId(connection.getConnectionId());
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
        if (onlineRouteService == null || connection.getUserId() == null || deviceId == null) {
            return;
        }
        onlineRouteService.unregister(
                connection.getUserId(), deviceId, connection.getSessionId(), connection.getConnectionId());
    }

    public long getOnlineUserCount() {
        return registry.getOnlineUserCount();
    }

    public long getTotalConnectionCount() {
        return registry.getTotalConnectionCount();
    }

    @PreDestroy
    public void destroy() {
        scheduler.shutdown();
        cleanupBatcher.shutdown(CLEANUP_SHUTDOWN_TIMEOUT);
        List<RouteUnregister> routesToUnregister = new ArrayList<>();
        List<LoginLeaseRenewal> leasesToRelease = new ArrayList<>();
        for (UserConnection connection : registry.values()) {
            RouteUnregister route = toRouteUnregister(connection);
            if (route != null) {
                routesToUnregister.add(route);
            }
            if (loginLeaseEnforced) {
                LoginLeaseRenewal renewal = toRenewal(connection);
                if (renewal != null) {
                    leasesToRelease.add(renewal);
                }
            }
        }
        batchCleanupRemoteState(routesToUnregister, leasesToRelease);
        registry.clear();
        log.info("event=connection_manager_destroyed");
    }

    private void bindIdentityLocked(UserConnection connection, SessionPrincipal session) {
        PlatformType platformType = PlatformType.fromName(session.getPlatform());
        connection.setUserId(session.getUserId());
        connection.setTenantId(session.getTenantId());
        connection.setSessionId(session.getSessionId());
        connection.setDeviceId(session.getDeviceId());
        connection.setPlatformType(platformType);
        connection.setPlatform(session.getPlatform());
        connection.setClientVersion(session.getClientVersion());
        connection.setTokenVersion(session.getTokenVersion());
        connection.setTokenIssuedAtMs(session.getLoginAt() == null ? 0L : session.getLoginAt());
        connection.setTokenExpiresAtMs(session.getExpiresAt() == null ? 0L : session.getExpiresAt());
        // IM Token 刚完成本地验签与撤销检查，首条命令复用默认 60 秒本地租约。
        connection.setSessionValidatedAt(System.currentTimeMillis());
    }

    private MultiLoginStrategy currentMultiLoginStrategy() {
        return resolveMultiLoginStrategy(connectionConfig.getMultiLoginStrategy());
    }

    private int currentMaxConnections() {
        return Math.max(1, connectionConfig.getMaxConnections());
    }

    private int currentMaxConnectionsPerUser() {
        return Math.max(1, connectionConfig.getMaxConnectionsPerUser());
    }

    private long currentConnectionTimeoutMs() {
        return Math.max(1_000L, connectionConfig.getTimeoutMs());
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

    private RemoteConnectionCleanupBatcher.DetachedCleanupPayload detachLocalForCleanup(String connectionId) {
        UserConnection removed = removeConnectionLocal(connectionId);
        if (removed == null) {
            return null;
        }
        RouteUnregister route = toRouteUnregister(removed);
        LoginLeaseRenewal lease = loginLeaseEnforced ? toRenewal(removed) : null;
        if (route == null && lease == null) {
            return null;
        }
        return new RemoteConnectionCleanupBatcher.DetachedCleanupPayload(route, lease);
    }

    private void batchCleanupRemoteState(
            List<RouteUnregister> routes,
            List<LoginLeaseRenewal> leases) {
        if (onlineRouteService != null && routes != null && !routes.isEmpty()) {
            for (int start = 0; start < routes.size(); start += SHUTDOWN_CLEANUP_CHUNK_SIZE) {
                int end = Math.min(start + SHUTDOWN_CLEANUP_CHUNK_SIZE, routes.size());
                List<RouteUnregister> slice = (start == 0 && end == routes.size())
                        ? routes
                        : new ArrayList<>(routes.subList(start, end));
                try {
                    onlineRouteService.unregisterBatch(slice);
                } catch (RuntimeException exception) {
                    log.warn("event=shutdown_route_unregister_failed batchSize={}",
                            slice.size(), SafeLogSanitizer.sanitizeThrowable(exception));
                }
            }
        }
        if (loginLeaseEnforced && loginLeaseStore != null && leases != null && !leases.isEmpty()) {
            for (int start = 0; start < leases.size(); start += SHUTDOWN_CLEANUP_CHUNK_SIZE) {
                int end = Math.min(start + SHUTDOWN_CLEANUP_CHUNK_SIZE, leases.size());
                List<LoginLeaseRenewal> slice = (start == 0 && end == leases.size())
                        ? leases
                        : new ArrayList<>(leases.subList(start, end));
                try {
                    loginLeaseStore.releaseBatch(slice);
                } catch (RuntimeException exception) {
                    log.warn("event=shutdown_login_lease_release_failed batchSize={}",
                            slice.size(), SafeLogSanitizer.sanitizeThrowable(exception));
                }
            }
        }
    }

    private RouteUnregister toRouteUnregister(UserConnection connection) {
        String deviceId = routeDeviceId(connection);
        if (connection == null || connection.getUserId() == null || deviceId == null
                || connection.getConnectionId() == null) {
            return null;
        }
        return new RouteUnregister(
                connection.getUserId(),
                deviceId,
                connection.getSessionId(),
                connection.getConnectionId());
    }

    private static KickoffCommand buildKickoffCommand(LoginLease victim, String reason) {
        KickoffCommand command = new KickoffCommand();
        command.setUserId(victim.userId());
        command.setSessionId(victim.sessionId());
        command.setDeviceId(victim.deviceId());
        command.setConnectionId(victim.connectionId());
        command.setLoginLeaseGeneration(victim.generation());
        command.setReason(reason);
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
            log.warn("event=login_lease_release_failed connectionId={}",
                    connection.getConnectionId(), SafeLogSanitizer.sanitizeThrowable(exception));
        }
    }

    private LoginLeaseRenewal toRenewal(UserConnection connection) {
        if (connection == null || connection.getLoginLeaseGeneration() == null
                || connection.getUserId() == null || connection.getConnectionId() == null) {
            return null;
        }
        return new LoginLeaseRenewal(
                Objects.toString(connection.getTenantId(), "default"),
                connection.getUserId(),
                connection.getConnectionId(),
                connection.getLoginLeaseGeneration());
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
}
