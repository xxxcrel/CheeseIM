package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.GatewayPushFrame;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.GatewayPushFrameType;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;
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
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.kqueue.KQueue;
import io.netty.channel.kqueue.KQueueIoHandler;
import io.netty.channel.kqueue.KQueueSocketChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.LengthFieldPrepender;
import io.netty.util.concurrent.ScheduledFuture;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * 基于 Netty 持久多路复用 TCP 连接的网关直连推流客户端。
 *
 * <p>按 {@code gatewayNode} 维护长连接、节点地址本地缓存与单节点断路器，供 postman 在线投递
 * 与 postoffice 跨节点踢线共用。</p>
 *
 * @author xxxcrel
 */
public class NettyGatewayPushTransport implements AsyncGatewayPushTransport {

    private static final Logger log = LoggerFactory.getLogger(NettyGatewayPushTransport.class);
    /** 内部网关直连长连接多路复用高并发帧，放宽写水位避免默认 64KB 瞬时触发误判 channel_unavailable。 */
    private static final WriteBufferWaterMark INTERNAL_PUSH_WATER_MARK =
            new WriteBufferWaterMark(1024 * 1024, 4 * 1024 * 1024);

    private final GatewayPushClientProperties properties;
    private final Function<String, String> endpointResolver;
    private final ObjectMapper objectMapper;
    private final EventLoopGroup eventLoopGroup;
    private final Class<? extends SocketChannel> channelClass;
    private final AtomicLong requestIdGenerator = new AtomicLong(1L);
    private final ConcurrentHashMap<String, CachedEndpoint> endpointCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, NodeSession> nodeSessions = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public NettyGatewayPushTransport(
            GatewayPushClientProperties properties,
            Function<String, String> endpointResolver,
            ObjectMapper objectMapper) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.endpointResolver = Objects.requireNonNull(endpointResolver, "endpointResolver");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        if (Epoll.isAvailable()) {
            this.eventLoopGroup = new MultiThreadIoEventLoopGroup(properties.getIoThreads(), EpollIoHandler.newFactory());
            this.channelClass = EpollSocketChannel.class;
        } else if (KQueue.isAvailable()) {
            this.eventLoopGroup = new MultiThreadIoEventLoopGroup(properties.getIoThreads(), KQueueIoHandler.newFactory());
            this.channelClass = KQueueSocketChannel.class;
        } else {
            this.eventLoopGroup = new MultiThreadIoEventLoopGroup(properties.getIoThreads(), NioIoHandler.newFactory());
            this.channelClass = NioSocketChannel.class;
        }
    }

    @Override
    public boolean isAvailable() {
        return !closed && properties.isEnabled();
    }

    @Override
    public GatewayPushResult pushDelivery(String gatewayNode, DispatchMessageReq req) {
        return pushDeliveryAsync(gatewayNode, req).join();
    }

    @Override
    public CompletableFuture<GatewayPushResult> pushDeliveryAsync(String gatewayNode, DispatchMessageReq req) {
        if (!isAvailable() || gatewayNode == null || gatewayNode.isBlank() || req == null) {
            return CompletableFuture.completedFuture(GatewayPushResult.fallback("transport_unavailable"));
        }
        long requestId = requestIdGenerator.getAndIncrement();
        return sendAsync(gatewayNode, req.getUserId(),
                GatewayPushFrame.deliveryRequest(requestId, properties.getAuthToken(), req));
    }

    @Override
    public GatewayPushResult pushKickoff(String gatewayNode, KickoffCommand command) {
        if (!isAvailable() || gatewayNode == null || gatewayNode.isBlank() || command == null) {
            return GatewayPushResult.fallback("transport_unavailable");
        }
        long requestId = requestIdGenerator.getAndIncrement();
        return sendAsync(gatewayNode, command.getUserId(),
                GatewayPushFrame.kickoffRequest(requestId, properties.getAuthToken(), command)).join();
    }

    private CompletableFuture<GatewayPushResult> sendAsync(
            String gatewayNode,
            String routeKey,
            GatewayPushFrame request) {
        NodeSession session = nodeSessions.computeIfAbsent(
                gatewayNode, node -> new NodeSession(node, properties.getChannelsPerNode()));
        long now = System.currentTimeMillis();
        if (session.isCircuitOpen(now)) {
            return CompletableFuture.completedFuture(GatewayPushResult.fallback("circuit_open"));
        }

        String endpoint = resolveEndpoint(gatewayNode, now);
        if (endpoint == null) {
            return CompletableFuture.completedFuture(GatewayPushResult.fallback(GatewayPushResult.DETAIL_ENDPOINT_MISSING));
        }

        if (session.inFlightCount.get() >= properties.getMaxInFlightPerNode()) {
            return CompletableFuture.completedFuture(GatewayPushResult.fallback("inflight_limit"));
        }

        ChannelSlot slot = session.selectSlot(routeKey);
        Channel channel = ensureChannel(session, slot, endpoint);
        if (channel == null || !channel.isActive() || !channel.isWritable()) {
            session.recordFailure(properties);
            endpointCache.remove(gatewayNode);
            return CompletableFuture.completedFuture(GatewayPushResult.fallback("channel_unavailable"));
        }

        CompletableFuture<GatewayPushFrame> future = new CompletableFuture<>();
        slot.inFlight.put(request.getRequestId(), future);
        session.inFlightCount.incrementAndGet();
        try {
            byte[] payload = objectMapper.writeValueAsBytes(request);
            ScheduledFuture<?> timeoutTask = channel.eventLoop().schedule(() -> {
                CompletableFuture<GatewayPushFrame> pending = removePending(session, slot, request.getRequestId());
                if (pending != null) {
                    pending.completeExceptionally(new TimeoutException("direct push request timeout"));
                }
            }, properties.getRequestTimeoutMs(), TimeUnit.MILLISECONDS);

            channel.writeAndFlush(Unpooled.wrappedBuffer(payload)).addListener(writeFuture -> {
                if (!writeFuture.isSuccess()) {
                    CompletableFuture<GatewayPushFrame> pending = removePending(session, slot, request.getRequestId());
                    if (pending != null) {
                        pending.completeExceptionally(writeFuture.cause());
                    }
                }
            });

            return future.handle((response, throwable) -> {
                timeoutTask.cancel(false);
                if (throwable == null) {
                    session.recordSuccess();
                    return toResult(response);
                }
                removePending(session, slot, request.getRequestId());
                session.recordFailure(properties);
                Throwable cause = throwable instanceof CompletionException && throwable.getCause() != null
                        ? throwable.getCause()
                        : throwable;
                if (cause instanceof TimeoutException) {
                    return GatewayPushResult.fallback("timeout");
                }
                endpointCache.remove(gatewayNode);
                log.debug("直连推流失败，gatewayNode={}", gatewayNode, cause);
                return GatewayPushResult.fallback(cause.getClass().getSimpleName());
            });
        } catch (Exception exception) {
            removePending(session, slot, request.getRequestId());
            session.recordFailure(properties);
            endpointCache.remove(gatewayNode);
            log.debug("直连推流失败，gatewayNode={}", gatewayNode, exception);
            return CompletableFuture.completedFuture(GatewayPushResult.fallback(exception.getClass().getSimpleName()));
        }
    }

    private CompletableFuture<GatewayPushFrame> removePending(NodeSession session, ChannelSlot slot, long requestId) {
        CompletableFuture<GatewayPushFrame> removed = slot.inFlight.remove(requestId);
        if (removed != null) {
            session.inFlightCount.decrementAndGet();
        }
        return removed;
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

    private Channel ensureChannel(NodeSession session, ChannelSlot slot, String endpoint) {
        Channel existing = slot.channel;
        if (existing != null && existing.isActive() && endpoint.equals(slot.connectedEndpoint)) {
            return existing;
        }
        synchronized (slot) {
            existing = slot.channel;
            if (existing != null && existing.isActive() && endpoint.equals(slot.connectedEndpoint)) {
                return existing;
            }
            if (existing != null) {
                existing.close();
                slot.channel = null;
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
                        .option(ChannelOption.WRITE_BUFFER_WATER_MARK, INTERNAL_PUSH_WATER_MARK)
                        .handler(new ChannelInitializer<SocketChannel>() {
                            @Override
                            protected void initChannel(SocketChannel ch) {
                                ch.pipeline().addLast(
                                        "frame-decoder",
                                        new LengthFieldBasedFrameDecoder(properties.getMaxFrameBytes(), 0, 4, 0, 4));
                                ch.pipeline().addLast("frame-encoder", new LengthFieldPrepender(4));
                                ch.pipeline().addLast("response-handler", new ClientResponseHandler(session, slot));
                            }
                        });
                ChannelFuture connectFuture = bootstrap.connect(hostPort.host, hostPort.port);
                if (!connectFuture.awaitUninterruptibly(properties.getConnectTimeoutMs(), TimeUnit.MILLISECONDS)
                        || !connectFuture.isSuccess()) {
                    return null;
                }
                slot.channel = connectFuture.channel();
                slot.connectedEndpoint = endpoint;
                return slot.channel;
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
            for (ChannelSlot slot : session.slots) {
                Channel ch = slot.channel;
                if (ch != null) {
                    ch.close();
                }
                failSlotInFlight(session, slot, new IllegalStateException("transport shutdown"));
            }
        }
        nodeSessions.clear();
        endpointCache.clear();
        eventLoopGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }

    private void failSlotInFlight(NodeSession session, ChannelSlot slot, Throwable cause) {
        for (Map.Entry<Long, CompletableFuture<GatewayPushFrame>> entry : slot.inFlight.entrySet()) {
            CompletableFuture<GatewayPushFrame> removed = removePending(session, slot, entry.getKey());
            if (removed != null) {
                removed.completeExceptionally(cause);
            }
        }
    }

    private final class ClientResponseHandler extends SimpleChannelInboundHandler<ByteBuf> {
        private final NodeSession session;
        private final ChannelSlot slot;

        private ClientResponseHandler(NodeSession session, ChannelSlot slot) {
            this.session = session;
            this.slot = slot;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) throws Exception {
            byte[] bytes = new byte[msg.readableBytes()];
            msg.readBytes(bytes);
            GatewayPushFrame frame = objectMapper.readValue(bytes, GatewayPushFrame.class);
            if (frame.getFrameType() == GatewayPushFrameType.PONG.getCode()) {
                return;
            }
            CompletableFuture<GatewayPushFrame> future = removePending(session, slot, frame.getRequestId());
            if (future != null) {
                future.complete(frame);
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            failSlotInFlight(session, slot, new IllegalStateException("channel closed"));
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            failSlotInFlight(session, slot, cause);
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

    private static final class ChannelSlot {
        private final ConcurrentHashMap<Long, CompletableFuture<GatewayPushFrame>> inFlight = new ConcurrentHashMap<>();
        private volatile Channel channel;
        private volatile String connectedEndpoint;
    }

    private static final class NodeSession {
        private final String gatewayNode;
        private final ChannelSlot[] slots;
        private final AtomicInteger inFlightCount = new AtomicInteger();
        private final AtomicInteger roundRobin = new AtomicInteger();
        private final AtomicInteger consecutiveFailures = new AtomicInteger();
        private final AtomicLong circuitOpenUntil = new AtomicLong();

        private NodeSession(String gatewayNode, int channelsPerNode) {
            this.gatewayNode = gatewayNode;
            int size = Math.max(1, channelsPerNode);
            this.slots = new ChannelSlot[size];
            for (int i = 0; i < size; i++) {
                this.slots[i] = new ChannelSlot();
            }
        }

        ChannelSlot selectSlot(String routeKey) {
            if (slots.length == 1) {
                return slots[0];
            }
            int idx = (routeKey != null && !routeKey.isBlank())
                    ? Math.floorMod(routeKey.hashCode(), slots.length)
                    : Math.floorMod(roundRobin.getAndIncrement(), slots.length);
            return slots[idx];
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
    }
}
