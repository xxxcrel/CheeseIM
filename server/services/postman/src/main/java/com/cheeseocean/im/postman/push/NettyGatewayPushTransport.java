package com.cheeseocean.im.postman.push;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.GatewayPushFrame;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.GatewayPushFrameType;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.kqueue.KQueue;
import io.netty.channel.kqueue.KQueueEventLoopGroup;
import io.netty.channel.kqueue.KQueueSocketChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.LengthFieldPrepender;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * 基于 Netty 持久多路复用 TCP 连接的网关直连推流客户端。
 *
 * <p>按 {@code gatewayNode} 维护长连接与单节点断路器；任一传输故障、超时、熔断或背压满载均返回
 * {@code transportReachable=false}，由调用方无缝回退至 Redis 节点队列。</p>
 */
@Component
@ConditionalOnProperty(prefix = "cheeseim.postman.direct-push", name = "enabled", havingValue = "true")
public class NettyGatewayPushTransport implements GatewayPushTransport {

    private static final Logger log = CommonLoggers.POSTMAN;

    private final GatewayPushClientProperties properties;
    private final Function<String, String> endpointResolver;
    private final ObjectMapper objectMapper;
    private final EventLoopGroup eventLoopGroup;
    private final Class<? extends SocketChannel> channelClass;
    private final AtomicLong requestIdGenerator = new AtomicLong(1L);
    private final ConcurrentHashMap<String, CachedEndpoint> endpointCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, NodeSession> nodeSessions = new ConcurrentHashMap<>();
    private volatile boolean closed;

    @Autowired
    public NettyGatewayPushTransport(
            GatewayPushClientProperties properties,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectMapper objectMapper) {
        this(properties, buildRedisEndpointResolver(redisTemplateProvider.getIfAvailable()), objectMapper);
    }

    public NettyGatewayPushTransport(
            GatewayPushClientProperties properties,
            Function<String, String> endpointResolver,
            ObjectMapper objectMapper) {
        this.properties = properties;
        this.endpointResolver = endpointResolver;
        this.objectMapper = objectMapper;
        if (Epoll.isAvailable()) {
            this.eventLoopGroup = new EpollEventLoopGroup(properties.getIoThreads());
            this.channelClass = EpollSocketChannel.class;
        } else if (KQueue.isAvailable()) {
            this.eventLoopGroup = new KQueueEventLoopGroup(properties.getIoThreads());
            this.channelClass = KQueueSocketChannel.class;
        } else {
            this.eventLoopGroup = new NioEventLoopGroup(properties.getIoThreads());
            this.channelClass = NioSocketChannel.class;
        }
    }

    @Override
    public boolean isAvailable() {
        return !closed && properties.isEnabled();
    }

    @Override
    public GatewayPushResult pushDelivery(String gatewayNode, DispatchMessageReq req) {
        if (!isAvailable() || gatewayNode == null || gatewayNode.isBlank() || req == null) {
            return GatewayPushResult.fallback("transport_unavailable");
        }
        long requestId = requestIdGenerator.getAndIncrement();
        return sendAndAwait(gatewayNode, GatewayPushFrame.deliveryRequest(requestId, properties.getAuthToken(), req));
    }

    @Override
    public GatewayPushResult pushKickoff(String gatewayNode, KickoffCommand command) {
        if (!isAvailable() || gatewayNode == null || gatewayNode.isBlank() || command == null) {
            return GatewayPushResult.fallback("transport_unavailable");
        }
        long requestId = requestIdGenerator.getAndIncrement();
        return sendAndAwait(gatewayNode, GatewayPushFrame.kickoffRequest(requestId, properties.getAuthToken(), command));
    }

    private GatewayPushResult sendAndAwait(String gatewayNode, GatewayPushFrame request) {
        NodeSession session = nodeSessions.computeIfAbsent(gatewayNode, NodeSession::new);
        long now = System.currentTimeMillis();
        if (session.isCircuitOpen(now)) {
            return GatewayPushResult.fallback("circuit_open");
        }

        String endpoint = resolveEndpoint(gatewayNode, now);
        if (endpoint == null) {
            return GatewayPushResult.fallback("endpoint_missing");
        }

        if (session.inFlight.size() >= properties.getMaxInFlightPerNode()) {
            return GatewayPushResult.fallback("inflight_limit");
        }

        Channel channel = ensureChannel(session, endpoint);
        if (channel == null || !channel.isActive() || !channel.isWritable()) {
            session.recordFailure(properties);
            endpointCache.remove(gatewayNode);
            return GatewayPushResult.fallback("channel_unavailable");
        }

        CompletableFuture<GatewayPushFrame> future = new CompletableFuture<>();
        session.inFlight.put(request.getRequestId(), future);
        try {
            byte[] payload = objectMapper.writeValueAsBytes(request);
            channel.writeAndFlush(Unpooled.wrappedBuffer(payload)).addListener(writeFuture -> {
                if (!writeFuture.isSuccess()) {
                    CompletableFuture<GatewayPushFrame> pending = session.inFlight.remove(request.getRequestId());
                    if (pending != null) {
                        pending.completeExceptionally(writeFuture.cause());
                    }
                }
            });
            GatewayPushFrame response = future.get(properties.getRequestTimeoutMs(), TimeUnit.MILLISECONDS);
            session.recordSuccess();
            return toResult(response);
        } catch (TimeoutException timeout) {
            session.inFlight.remove(request.getRequestId());
            session.recordFailure(properties);
            return GatewayPushResult.fallback("timeout");
        } catch (Exception exception) {
            session.inFlight.remove(request.getRequestId());
            session.recordFailure(properties);
            endpointCache.remove(gatewayNode);
            log.debug("直连推流失败，回退节点队列，gatewayNode={}", gatewayNode, exception);
            return GatewayPushResult.fallback(exception.getClass().getSimpleName());
        }
    }

    private GatewayPushResult toResult(GatewayPushFrame response) {
        if (response == null || response.getStatusCode() == null) {
            return GatewayPushResult.fallback("empty_response");
        }
        GatewayPushStatus status = GatewayPushStatus.fromCode(response.getStatusCode());
        return switch (status) {
            case DELIVERED -> GatewayPushResult.delivered();
            case NO_CONN -> GatewayPushResult.noConn();
            case UNWRITABLE -> GatewayPushResult.unwritable(response.getMessage());
            case REJECTED -> GatewayPushResult.rejected(response.getMessage());
            case FAILED -> GatewayPushResult.failed(response.getMessage());
        };
    }

    private String resolveEndpoint(String gatewayNode, long now) {
        CachedEndpoint cached = endpointCache.get(gatewayNode);
        if (cached != null && now < cached.expiresAtMillis) {
            return cached.endpoint;
        }
        String resolved = null;
        try {
            resolved = endpointResolver.apply(gatewayNode);
        } catch (Exception exception) {
            log.debug("查询直连推流节点地址失败，gatewayNode={}", gatewayNode, exception);
        }
        String normalized = (resolved == null || resolved.isBlank()) ? null : resolved.trim();
        long ttl = normalized == null
                ? Math.min(2_000L, properties.getEndpointCacheTtlMs())
                : properties.getEndpointCacheTtlMs();
        endpointCache.put(gatewayNode, new CachedEndpoint(normalized, now + ttl));
        return normalized;
    }

    private Channel ensureChannel(NodeSession session, String endpoint) {
        Channel existing = session.channel;
        if (existing != null && existing.isActive() && endpoint.equals(session.connectedEndpoint)) {
            return existing;
        }
        synchronized (session) {
            existing = session.channel;
            if (existing != null && existing.isActive() && endpoint.equals(session.connectedEndpoint)) {
                return existing;
            }
            if (existing != null) {
                existing.close();
                session.channel = null;
            }
            HostPort hostPort = HostPort.parse(endpoint);
            if (hostPort == null) {
                return null;
            }
            try {
                Bootstrap bootstrap = new Bootstrap();
                bootstrap.group(eventLoopGroup)
                        .channel(channelClass)
                        .option(ChannelOption.TCP_NODELAY, true)
                        .option(ChannelOption.SO_KEEPALIVE, true)
                        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, properties.getConnectTimeoutMs())
                        .handler(new ChannelInitializer<SocketChannel>() {
                            @Override
                            protected void initChannel(SocketChannel ch) {
                                ch.pipeline().addLast(
                                        "frame-decoder",
                                        new LengthFieldBasedFrameDecoder(properties.getMaxFrameBytes(), 0, 4, 0, 4));
                                ch.pipeline().addLast("frame-encoder", new LengthFieldPrepender(4));
                                ch.pipeline().addLast("response-handler", new ClientResponseHandler(session));
                            }
                        });
                ChannelFuture connectFuture = bootstrap.connect(hostPort.host, hostPort.port);
                if (!connectFuture.awaitUninterruptibly(properties.getConnectTimeoutMs(), TimeUnit.MILLISECONDS)
                        || !connectFuture.isSuccess()) {
                    return null;
                }
                session.channel = connectFuture.channel();
                session.connectedEndpoint = endpoint;
                return session.channel;
            } catch (Exception exception) {
                log.debug("建立直连推流连接失败，gatewayNode={}, endpoint={}", session.gatewayNode, endpoint, exception);
                return null;
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        closed = true;
        for (NodeSession session : nodeSessions.values()) {
            Channel ch = session.channel;
            if (ch != null) {
                ch.close();
            }
            session.failAllInFlight(new IllegalStateException("transport shutdown"));
        }
        nodeSessions.clear();
        endpointCache.clear();
        eventLoopGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }

    private static Function<String, String> buildRedisEndpointResolver(StringRedisTemplate redisTemplate) {
        if (redisTemplate == null) {
            return ignored -> null;
        }
        return nodeId -> redisTemplate.opsForValue().get(RedisKeys.gatewayPushEndpoint(nodeId));
    }

    private final class ClientResponseHandler extends SimpleChannelInboundHandler<ByteBuf> {
        private final NodeSession session;

        private ClientResponseHandler(NodeSession session) {
            this.session = session;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) throws Exception {
            byte[] bytes = new byte[msg.readableBytes()];
            msg.readBytes(bytes);
            GatewayPushFrame frame = objectMapper.readValue(bytes, GatewayPushFrame.class);
            if (frame.getFrameType() == GatewayPushFrameType.PONG.getCode()) {
                return;
            }
            CompletableFuture<GatewayPushFrame> future = session.inFlight.remove(frame.getRequestId());
            if (future != null) {
                future.complete(frame);
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            session.failAllInFlight(new IllegalStateException("channel closed"));
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            session.failAllInFlight(cause);
            ctx.close();
        }
    }

    private record CachedEndpoint(String endpoint, long expiresAtMillis) {
    }

    private record HostPort(String host, int port) {
        static HostPort parse(String endpoint) {
            int idx = endpoint.lastIndexOf(':');
            if (idx <= 0 || idx >= endpoint.length() - 1) {
                return null;
            }
            try {
                int port = Integer.parseInt(endpoint.substring(idx + 1).trim());
                if (port <= 0 || port > 65535) {
                    return null;
                }
                return new HostPort(endpoint.substring(0, idx).trim(), port);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
    }

    private static final class NodeSession {
        private final String gatewayNode;
        private final ConcurrentHashMap<Long, CompletableFuture<GatewayPushFrame>> inFlight = new ConcurrentHashMap<>();
        private final AtomicInteger consecutiveFailures = new AtomicInteger();
        private final AtomicLong circuitOpenUntil = new AtomicLong();
        private volatile Channel channel;
        private volatile String connectedEndpoint;

        private NodeSession(String gatewayNode) {
            this.gatewayNode = gatewayNode;
        }

        boolean isCircuitOpen(long now) {
            return now < circuitOpenUntil.get();
        }

        void recordSuccess() {
            consecutiveFailures.set(0);
            circuitOpenUntil.set(0L);
        }

        void recordFailure(GatewayPushClientProperties properties) {
            if (consecutiveFailures.incrementAndGet() >= properties.getCircuitBreakerFailureThreshold()) {
                circuitOpenUntil.set(System.currentTimeMillis() + properties.getCircuitBreakerOpenMs());
                consecutiveFailures.set(0);
            }
        }

        void failAllInFlight(Throwable cause) {
            for (Map.Entry<Long, CompletableFuture<GatewayPushFrame>> entry : inFlight.entrySet()) {
                CompletableFuture<GatewayPushFrame> removed = inFlight.remove(entry.getKey());
                if (removed != null) {
                    removed.completeExceptionally(cause);
                }
            }
        }
    }
}
