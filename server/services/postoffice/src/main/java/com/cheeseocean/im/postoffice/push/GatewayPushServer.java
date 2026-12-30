package com.cheeseocean.im.postoffice.push;

import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.core.constants.RedisKeys;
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
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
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
 * <p>复用网关共享 Netty EventLoop，接收来自 postmaster（在线投递与控制通知）及对等 postoffice 节点（跨节点踢线）
 * 的持久 TCP 多路复用帧，并在 Redis 注册 {@code gateway:push:node:{nodeId} -> host:port} 带 TTL 心跳续期。</p>
 *
 * @author xxxcrel
 */
@Component
@ConditionalOnProperty(prefix = "cheeseim.postoffice.direct-push", name = "enabled", havingValue = "true", matchIfMissing = true)
public class GatewayPushServer {

    private static final Logger log = CommonLoggers.POSTOFFICE;
    private static final WriteBufferWaterMark INTERNAL_PUSH_WATER_MARK =
            new WriteBufferWaterMark(1024 * 1024, 4 * 1024 * 1024);

    private final GatewayPushServerProperties properties;
    private final NettyTransportSupport transportSupport;
    private final OnlineDispatcher onlineDispatcher;
    private final ConnectionManager connectionManager;
    private final NodeIdentityProvider nodeIdentityProvider;
    private final StringRedisTemplate redisTemplate;
    private final LifecycleStateProvider lifecycleStateProvider;

    private ExecutorService controlExecutor;
    private ExecutorService[] deliveryShards;
    private EventLoopGroup pushWorkerGroup;
    private ScheduledExecutorService endpointScheduler;
    private Channel serverChannel;
    private volatile int boundPort = -1;
    private volatile String advertisedEndpoint;

    @Autowired
    public GatewayPushServer(
            GatewayPushServerProperties properties,
            NettyTransportSupport transportSupport,
            AsyncOnlineDispatcher asyncOnlineDispatcher,
            ConnectionManager connectionManager,
            NodeIdentityProvider nodeIdentityProvider,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectProvider<LifecycleStateProvider> lifecycleStateProvider) {
        this(properties, transportSupport, (OnlineDispatcher) asyncOnlineDispatcher,
                connectionManager, nodeIdentityProvider, redisTemplateProvider, lifecycleStateProvider);
    }

    GatewayPushServer(
            GatewayPushServerProperties properties,
            NettyTransportSupport transportSupport,
            OnlineDispatcher onlineDispatcher,
            ConnectionManager connectionManager,
            NodeIdentityProvider nodeIdentityProvider,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectProvider<LifecycleStateProvider> lifecycleStateProvider) {
        this.properties = properties;
        this.transportSupport = transportSupport;
        this.onlineDispatcher = onlineDispatcher;
        this.connectionManager = connectionManager;
        this.nodeIdentityProvider = nodeIdentityProvider;
        this.redisTemplate = redisTemplateProvider == null ? null : redisTemplateProvider.getIfAvailable();
        this.lifecycleStateProvider = lifecycleStateProvider == null ? null : lifecycleStateProvider.getIfAvailable();
    }

    @PostConstruct
    public void start() throws InterruptedException {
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

        registerEndpoint();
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

        log.info("event=gateway_push_server_started nodeId={} endpoint={} transport={}",
                nodeIdentityProvider.getNodeId(), advertisedEndpoint, transportSupport.transportMode());
    }

    @PreDestroy
    public void stop() {
        if (endpointScheduler != null) {
            endpointScheduler.shutdownNow();
        }
        unregisterEndpointSafely();
        if (serverChannel != null) {
            serverChannel.close().syncUninterruptibly();
        }
        if (controlExecutor != null) {
            controlExecutor.shutdownNow();
        }
        if (deliveryShards != null) {
            for (ExecutorService shard : deliveryShards) {
                shard.shutdownNow();
            }
        }
        if (pushWorkerGroup != null) {
            pushWorkerGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    public int getBoundPort() {
        return boundPort;
    }

    private void registerEndpoint() {
        if (redisTemplate == null || advertisedEndpoint == null) {
            return;
        }
        String key = RedisKeys.gatewayPushEndpoint(nodeIdentityProvider.getNodeId());
        redisTemplate.opsForValue().set(key, advertisedEndpoint, Duration.ofSeconds(properties.getEndpointTtlSeconds()));
    }

    private void registerEndpointSafely() {
        try {
            registerEndpoint();
        } catch (Exception exception) {
            log.warn("event=gateway_push_endpoint_refresh_failed nodeId={}",
                    nodeIdentityProvider.getNodeId(), SafeLogSanitizer.sanitizeThrowable(exception));
        }
    }

    private void unregisterEndpointSafely() {
        if (redisTemplate == null) {
            return;
        }
        try {
            String key = RedisKeys.gatewayPushEndpoint(nodeIdentityProvider.getNodeId());
            String current = redisTemplate.opsForValue().get(key);
            if (advertisedEndpoint != null && advertisedEndpoint.equals(current)) {
                redisTemplate.delete(key);
            }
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
