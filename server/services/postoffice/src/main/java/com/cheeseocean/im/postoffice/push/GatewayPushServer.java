package com.cheeseocean.im.postoffice.push;

import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.core.gateway.GatewayPushEndpointRegistry;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.node.LifecycleStateProvider;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.delivery.AsyncOnlineDispatcher;
import com.cheeseocean.im.postoffice.server.NettyTransportSupport;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.LengthFieldPrepender;
import io.netty.handler.timeout.IdleStateHandler;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * postoffice 内部直连推流服务端。
 *
 * <p>基于 {@link SmartLifecycle} 纳入统一启停阶段（{@code phase = Integer.MAX_VALUE - 150}），
 * 复用网关共享 Netty EventLoop，接收来自 postmaster（在线投递与控制通知）及对等 postoffice 节点（跨节点踢线）
 * 的持久 TCP 多路复用帧，并经 {@link GatewayPushEndpointRegistry} 注册带 TTL 心跳续期的直推端点。</p>
 *
 * @author xxxcrel
 */
@Component
@ConditionalOnProperty(prefix = "cheeseim.postoffice.direct-push", name = "enabled", havingValue = "true", matchIfMissing = true)
public class GatewayPushServer implements SmartLifecycle {

    public static final int LIFECYCLE_PHASE = Integer.MAX_VALUE - 150;
    private static final Logger log = CommonLoggers.POSTOFFICE;
    private static final WriteBufferWaterMark INTERNAL_PUSH_WATER_MARK =
            new WriteBufferWaterMark(1024 * 1024, 4 * 1024 * 1024);

    private final GatewayPushServerProperties properties;
    private final NettyTransportSupport transportSupport;
    private final OnlineDispatcher onlineDispatcher;
    private final ConnectionManager connectionManager;
    private final NodeIdentityProvider nodeIdentityProvider;
    private final GatewayPushEndpointRegistry endpointRegistry;
    private final LifecycleStateProvider lifecycleStateProvider;

    private ExecutorService controlExecutor;
    private ExecutorService[] deliveryShards;
    private EventLoopGroup pushWorkerGroup;
    private ScheduledExecutorService endpointScheduler;
    private Channel serverChannel;
    private volatile int boundPort = -1;
    private volatile String advertisedEndpoint;
    private volatile boolean running;

    @Autowired
    public GatewayPushServer(
            GatewayPushServerProperties properties,
            NettyTransportSupport transportSupport,
            AsyncOnlineDispatcher asyncOnlineDispatcher,
            ConnectionManager connectionManager,
            NodeIdentityProvider nodeIdentityProvider,
            ObjectProvider<GatewayPushEndpointRegistry> endpointRegistryProvider,
            ObjectProvider<LifecycleStateProvider> lifecycleStateProvider) {
        this(properties, transportSupport, (OnlineDispatcher) asyncOnlineDispatcher,
                connectionManager, nodeIdentityProvider, endpointRegistryProvider, lifecycleStateProvider);
    }

    GatewayPushServer(
            GatewayPushServerProperties properties,
            NettyTransportSupport transportSupport,
            OnlineDispatcher onlineDispatcher,
            ConnectionManager connectionManager,
            NodeIdentityProvider nodeIdentityProvider,
            ObjectProvider<GatewayPushEndpointRegistry> endpointRegistryProvider,
            ObjectProvider<LifecycleStateProvider> lifecycleStateProvider) {
        this.properties = properties;
        this.transportSupport = transportSupport;
        this.onlineDispatcher = onlineDispatcher;
        this.connectionManager = connectionManager;
        this.nodeIdentityProvider = nodeIdentityProvider;
        this.endpointRegistry = endpointRegistryProvider == null ? null : endpointRegistryProvider.getIfAvailable();
        this.lifecycleStateProvider = lifecycleStateProvider == null ? null : lifecycleStateProvider.getIfAvailable();
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        if (properties.isRequireAuthToken()
                && (properties.getAuthToken() == null || properties.getAuthToken().isBlank())) {
            throw new IllegalStateException(
                    "cheeseim.postoffice.direct-push.auth-token must be configured when require-auth-token=true");
        }
        int shardCount = properties.getWorkerThreads();
        int controlThreads = properties.getControlWorkerThreads();
        int queueCap = Math.max(64, properties.getWorkerQueueCapacity() / shardCount);
        this.controlExecutor = createWorkerPool("gateway-push-control", controlThreads, queueCap * controlThreads);
        this.deliveryShards = new ExecutorService[shardCount];
        for (int i = 0; i < shardCount; i++) {
            this.deliveryShards[i] = createSingleWorker("gateway-push-worker-" + i, queueCap);
        }

        GatewayPushServerHandler handler = new GatewayPushServerHandler(
                onlineDispatcher,
                connectionManager,
                controlExecutor,
                deliveryShards,
                properties.getAuthToken(),
                lifecycleStateProvider);

        this.pushWorkerGroup = transportSupport.createDedicatedEventLoopGroup(
                Math.max(2, Runtime.getRuntime().availableProcessors()),
                "gateway-push-io");

        try {
            ServerBootstrap bootstrap = new ServerBootstrap();
            bootstrap.group(transportSupport.bossGroup(), pushWorkerGroup)
                    .channel(transportSupport.serverChannelClass())
                    .option(ChannelOption.SO_BACKLOG, 1024)
                    .option(ChannelOption.SO_REUSEADDR, true)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, INTERNAL_PUSH_WATER_MARK)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast("idle-state", new IdleStateHandler(0, 0, 120, TimeUnit.SECONDS));
                            ch.pipeline().addLast(
                                    "frame-decoder",
                                    new LengthFieldBasedFrameDecoder(properties.getMaxFrameBytes(), 0, 4, 0, 4));
                            ch.pipeline().addLast("frame-encoder", new LengthFieldPrepender(4));
                            ch.pipeline().addLast("push-handler", handler);
                        }
                    });
            transportSupport.configureNativeOptions(bootstrap);

            this.serverChannel = bootstrap.bind(properties.getHost(), properties.getPort()).sync().channel();
            this.boundPort = ((InetSocketAddress) serverChannel.localAddress()).getPort();
            this.advertisedEndpoint = resolveAdvertiseHost() + ":" + boundPort;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            cleanupResources();
            throw new IllegalStateException("Interrupted while starting GatewayPushServer", ex);
        } catch (RuntimeException ex) {
            cleanupResources();
            throw ex;
        }

        // 启动期状态存储瞬态不可达时由心跳定时任务自动补偿注册，避免阻断进程启动与 readiness 探针收敛。
        registerEndpointSafely();
        this.endpointScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "gateway-push-endpoint-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        this.endpointScheduler.scheduleWithFixedDelay(
                this::registerEndpointSafely,
                properties.getHeartbeatIntervalMs(),
                properties.getHeartbeatIntervalMs(),
                TimeUnit.MILLISECONDS);
        this.running = true;

        log.info("event=gateway_push_server_started nodeId={} endpoint={} transport={}",
                nodeIdentityProvider.getNodeId(), advertisedEndpoint, transportSupport.transportMode());
    }

    @Override
    public synchronized void stop() {
        if (!running && serverChannel == null) {
            return;
        }
        running = false;
        if (endpointScheduler != null) {
            endpointScheduler.shutdownNow();
            endpointScheduler = null;
        }
        unregisterEndpointSafely();
        cleanupResources();
        boundPort = -1;
    }

    @Override
    public void stop(Runnable callback) {
        try {
            stop();
        } finally {
            callback.run();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    @Override
    public int getPhase() {
        return LIFECYCLE_PHASE;
    }

    public int getBoundPort() {
        return boundPort;
    }

    private void cleanupResources() {
        if (serverChannel != null) {
            serverChannel.close().syncUninterruptibly();
            serverChannel = null;
        }
        if (controlExecutor != null) {
            controlExecutor.shutdownNow();
            controlExecutor = null;
        }
        if (deliveryShards != null) {
            for (ExecutorService shard : deliveryShards) {
                if (shard != null) {
                    shard.shutdownNow();
                }
            }
            deliveryShards = null;
        }
        if (pushWorkerGroup != null) {
            pushWorkerGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            pushWorkerGroup = null;
        }
    }

    private void registerEndpointSafely() {
        if (endpointRegistry == null || advertisedEndpoint == null) {
            return;
        }
        try {
            endpointRegistry.register(
                    nodeIdentityProvider.getNodeId(),
                    advertisedEndpoint,
                    Duration.ofSeconds(properties.getEndpointTtlSeconds()));
        } catch (Exception exception) {
            log.warn("event=gateway_push_endpoint_refresh_failed nodeId={}",
                    nodeIdentityProvider.getNodeId(), SafeLogSanitizer.sanitizeThrowable(exception));
        }
    }

    private void unregisterEndpointSafely() {
        if (endpointRegistry == null || advertisedEndpoint == null) {
            return;
        }
        try {
            endpointRegistry.unregisterIfMatches(nodeIdentityProvider.getNodeId(), advertisedEndpoint);
        } catch (Exception exception) {
            log.warn("event=gateway_push_endpoint_deregister_failed nodeId={}",
                    nodeIdentityProvider.getNodeId(), SafeLogSanitizer.sanitizeThrowable(exception));
        }
    }

    private String resolveAdvertiseHost() {
        if (properties.getAdvertiseHost() != null && !properties.getAdvertiseHost().isBlank()) {
            return properties.getAdvertiseHost().trim();
        }
        String host = properties.getHost();
        if (host != null && !host.isBlank() && !"0.0.0.0".equals(host) && !"::".equals(host)) {
            return host.trim();
        }
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (Exception ignored) {
            return "127.0.0.1";
        }
    }

    private ExecutorService createSingleWorker(String name, int queueCapacity) {
        return createWorkerPool(name, 1, queueCapacity);
    }

    private ExecutorService createWorkerPool(String name, int threads, int queueCapacity) {
        AtomicInteger idx = new AtomicInteger(1);
        int boundedThreads = Math.max(1, threads);
        return new ThreadPoolExecutor(
                boundedThreads,
                boundedThreads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(Math.max(1, queueCapacity)),
                r -> {
                    Thread t = new Thread(r, name + "-" + idx.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }
}
