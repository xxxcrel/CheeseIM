package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.GatewayPushFrame;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.GatewayPushFrameType;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;
import com.cheeseocean.im.common.api.protocol.ProtoGatewayPushFrameMapper;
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
import io.netty.util.HashedWheelTimer;
import io.netty.util.Timeout;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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
    private final EventLoopGroup eventLoopGroup;
    private final Class<? extends SocketChannel> channelClass;
    private final AtomicLong requestIdGenerator = new AtomicLong(1L);
    private final ConcurrentHashMap<String, CachedEndpoint> endpointCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, NodeSession> nodeSessions = new ConcurrentHashMap<>();
    /** O(1) 时间轮管理直推超时，避免高并发下逐帧在 Netty EventLoop 任务队列插入/取消定时节点。 */
    private final HashedWheelTimer timeoutWheel = new HashedWheelTimer(
            runnable -> {
                Thread thread = new Thread(runnable, "gateway-push-timeout-wheel");
                thread.setDaemon(true);
                return thread;
            },
            10,
            TimeUnit.MILLISECONDS,
            512);
    private volatile boolean closed;

    public NettyGatewayPushTransport(
            GatewayPushClientProperties properties,
            Function<String, String> endpointResolver) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.endpointResolver = Objects.requireNonNull(endpointResolver, "endpointResolver");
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

    /**
     * 兼容历史构造签名；通道编解码已全面切换为二进制 Protobuf，不再依赖 Jackson。
     */
    public NettyGatewayPushTransport(
            GatewayPushClientProperties properties,
            Function<String, String> endpointResolver,
            ObjectMapper ignoredObjectMapper) {
        this(properties, endpointResolver);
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
        return sendFrameAsync(gatewayNode, req.getUserId(),
                GatewayPushFrame.deliveryRequest(requestId, properties.getAuthToken(), req))
                .thenApply(this::toSingleResult);
    }

    @Override
    public boolean supportsBatchDelivery() {
        return true;
    }

    @Override
    public CompletableFuture<List<GatewayPushResult>> pushDeliveryBatchAsync(
            String gatewayNode,
            List<DispatchMessageReq> requests) {
        if (requests == null || requests.isEmpty()) {
            return CompletableFuture.completedFuture(List.of());
        }
        if (requests.size() == 1) {
            return pushDeliveryAsync(gatewayNode, requests.get(0)).thenApply(List::of);
        }
        if (!isAvailable() || gatewayNode == null || gatewayNode.isBlank()) {
            return CompletableFuture.completedFuture(
                    Collections.nCopies(requests.size(), GatewayPushResult.fallback("transport_unavailable")));
        }

        NodeSession session = nodeSessions.computeIfAbsent(
                gatewayNode, node -> new NodeSession(node, properties.getChannelsPerNode(), properties.getMaxInFlightPerNode()));
        int slotCount = session.slots.length;
        Map<Integer, List<IndexedReq>> bySlot = new LinkedHashMap<>();
        for (int i = 0; i < requests.size(); i++) {
            DispatchMessageReq req = requests.get(i);
            int slotIdx = session.slotIndex(req == null ? null : req.getUserId());
            bySlot.computeIfAbsent(slotIdx % slotCount, ignored -> new ArrayList<>())
                    .add(new IndexedReq(i, req));
        }

        GatewayPushResult[] assembled = new GatewayPushResult[requests.size()];
        int maxChunk = properties.getMaxBatchFrameItems();
        List<CompletableFuture<Void>> chunkFutures = new ArrayList<>();
        for (Map.Entry<Integer, List<IndexedReq>> entry : bySlot.entrySet()) {
            ChannelSlot slot = session.slots[entry.getKey()];
            List<IndexedReq> slotItems = entry.getValue();
            for (int start = 0; start < slotItems.size(); start += maxChunk) {
                List<IndexedReq> chunk = slotItems.subList(start, Math.min(start + maxChunk, slotItems.size()));
                List<DispatchMessageReq> chunkReqs = new ArrayList<>(chunk.size());
                for (IndexedReq item : chunk) {
                    chunkReqs.add(item.req());
                }
                long requestId = requestIdGenerator.getAndIncrement();
                GatewayPushFrame batchFrame = GatewayPushFrame.deliveryBatchRequest(
                        requestId, properties.getAuthToken(), chunkReqs);
                CompletableFuture<Void> chunkFuture = sendFrameOnSlotAsync(gatewayNode, session, slot, batchFrame)
                        .thenAccept(outcome -> {
                            List<GatewayPushResult> chunkResults = toBatchResults(outcome, chunk.size());
                            for (int idx = 0; idx < chunk.size(); idx++) {
                                assembled[chunk.get(idx).index()] = chunkResults.get(idx);
                            }
                        });
                chunkFutures.add(chunkFuture);
            }
        }
        return CompletableFuture.allOf(chunkFutures.toArray(new CompletableFuture<?>[0]))
                .thenApply(ignored -> Arrays.asList(assembled));
    }

    @Override
    public CompletableFuture<GatewayPushResult> pushKickoffAsync(String gatewayNode, KickoffCommand command) {
        if (!isAvailable() || gatewayNode == null || gatewayNode.isBlank() || command == null) {
            return CompletableFuture.completedFuture(GatewayPushResult.fallback("transport_unavailable"));
        }
        long requestId = requestIdGenerator.getAndIncrement();
        return sendFrameAsync(gatewayNode, command.getUserId(),
                GatewayPushFrame.kickoffRequest(requestId, properties.getAuthToken(), command))
                .thenApply(this::toSingleResult);
    }

    @Override
    public GatewayPushResult pushKickoff(String gatewayNode, KickoffCommand command) {
        return pushKickoffAsync(gatewayNode, command).join();
    }

    @Override
    public long remainingCircuitOpenMillis(String gatewayNode) {
        if (gatewayNode == null || gatewayNode.isBlank()) {
            return 0L;
        }
        NodeSession session = nodeSessions.get(gatewayNode);
        if (session == null) {
            return 0L;
        }
        return session.remainingCircuitOpenMillis(System.currentTimeMillis());
    }

    private CompletableFuture<FrameOutcome> sendFrameAsync(
            String gatewayNode,
            String routeKey,
            GatewayPushFrame request) {
        NodeSession session = nodeSessions.computeIfAbsent(
                gatewayNode, node -> new NodeSession(node, properties.getChannelsPerNode(), properties.getMaxInFlightPerNode()));
        ChannelSlot slot = session.selectSlot(routeKey);
        return sendFrameOnSlotAsync(gatewayNode, session, slot, request);
    }

    private CompletableFuture<FrameOutcome> sendFrameOnSlotAsync(
            String gatewayNode,
            NodeSession session,
            ChannelSlot slot,
            GatewayPushFrame request) {
        long now = System.currentTimeMillis();
        CircuitPermit permit = session.tryAcquireCircuitPermit(now);
        if (permit == CircuitPermit.REJECTED) {
            return CompletableFuture.completedFuture(FrameOutcome.fallback("circuit_open"));
        }
        boolean halfOpenProbe = permit == CircuitPermit.HALF_OPEN_PROBE;

        String endpoint = resolveEndpoint(gatewayNode, now);
        if (endpoint == null) {
            if (halfOpenProbe) {
                session.releaseHalfOpenProbeWithoutOutcome();
            }
            return CompletableFuture.completedFuture(FrameOutcome.fallback(GatewayPushResult.DETAIL_ENDPOINT_MISSING));
        }

        if (!halfOpenProbe && session.inFlightCount.get() >= session.effectiveInFlightLimit()) {
            return CompletableFuture.completedFuture(FrameOutcome.fallback("inflight_limit"));
        }

        return ensureChannelAsync(session, slot, endpoint)
                .thenCompose(channel -> writeFrameOnChannelAsync(
                        gatewayNode, session, slot, request, halfOpenProbe, channel));
    }

    private CompletableFuture<FrameOutcome> writeFrameOnChannelAsync(
            String gatewayNode,
            NodeSession session,
            ChannelSlot slot,
            GatewayPushFrame request,
            boolean halfOpenProbe,
            Channel channel) {
        if (channel == null || !channel.isActive() || !channel.isWritable()) {
            session.recordTransportFailure(properties, halfOpenProbe);
            endpointCache.remove(gatewayNode);
            return CompletableFuture.completedFuture(FrameOutcome.fallback("channel_unavailable"));
        }

        CompletableFuture<GatewayPushFrame> future = new CompletableFuture<>();
        slot.inFlight.put(request.getRequestId(), future);
        session.inFlightCount.incrementAndGet();
        try {
            byte[] payload = ProtoGatewayPushFrameMapper.toBytes(request);
            Timeout timeoutTask = timeoutWheel.newTimeout(timeout -> {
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
                timeoutTask.cancel();
                if (throwable == null) {
                    session.recordSuccess(properties, halfOpenProbe);
                    return FrameOutcome.success(response);
                }
                removePending(session, slot, request.getRequestId());
                Throwable cause = throwable instanceof CompletionException && throwable.getCause() != null
                        ? throwable.getCause()
                        : throwable;
                if (cause instanceof TimeoutException) {
                    session.recordTimeoutFailure(properties, halfOpenProbe);
                    return FrameOutcome.fallback("timeout");
                }
                session.recordTransportFailure(properties, halfOpenProbe);
                endpointCache.remove(gatewayNode);
                log.debug("直连推流失败，gatewayNode={}", gatewayNode, cause);
                return FrameOutcome.fallback(cause.getClass().getSimpleName());
            });
        } catch (Exception exception) {
            removePending(session, slot, request.getRequestId());
            session.recordTransportFailure(properties, halfOpenProbe);
            endpointCache.remove(gatewayNode);
            log.debug("直连推流失败，gatewayNode={}", gatewayNode, exception);
            return CompletableFuture.completedFuture(FrameOutcome.fallback(exception.getClass().getSimpleName()));
        }
    }

    private GatewayPushResult toSingleResult(FrameOutcome outcome) {
        if (outcome.fallbackDetail() != null) {
            return GatewayPushResult.fallback(outcome.fallbackDetail());
        }
        return toResult(outcome.frame());
    }

    private List<GatewayPushResult> toBatchResults(FrameOutcome outcome, int expectedSize) {
        if (outcome.fallbackDetail() != null) {
            return Collections.nCopies(expectedSize, GatewayPushResult.fallback(outcome.fallbackDetail()));
        }
        GatewayPushFrame response = outcome.frame();
        if (response == null) {
            return Collections.nCopies(expectedSize, GatewayPushResult.fallback("empty_response"));
        }
        List<GatewayPushFrame.BatchItemResult> items = response.getBatchResults();
        if (items == null || items.isEmpty()) {
            GatewayPushResult single = toResult(response);
            return Collections.nCopies(expectedSize, single);
        }
        List<GatewayPushResult> results = new ArrayList<>(expectedSize);
        for (int i = 0; i < expectedSize; i++) {
            if (i >= items.size() || items.get(i) == null || items.get(i).getStatusCode() == null) {
                results.add(GatewayPushResult.fallback("missing_batch_item"));
                continue;
            }
            GatewayPushFrame.BatchItemResult item = items.get(i);
            results.add(toStatusResult(item.getStatusCode(), item.getMessage()));
        }
        return results;
    }

    private record IndexedReq(int index, DispatchMessageReq req) {
    }

    private record FrameOutcome(GatewayPushFrame frame, String fallbackDetail) {
        static FrameOutcome success(GatewayPushFrame frame) {
            return new FrameOutcome(frame, null);
        }

        static FrameOutcome fallback(String detail) {
            return new FrameOutcome(null, detail);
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
        return toStatusResult(response.getStatusCode(), response.getMessage());
    }

    private GatewayPushResult toStatusResult(int statusCode, String message) {
        GatewayPushStatus status = GatewayPushStatus.fromCode(statusCode);
        return switch (status) {
            case DELIVERED -> GatewayPushResult.delivered();
            case NO_CONN -> GatewayPushResult.noConn();
            case UNWRITABLE -> GatewayPushResult.unwritable(message);
            case REJECTED -> GatewayPushResult.rejected(message);
            case FAILED -> GatewayPushResult.failed(message);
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

    /**
     * 无锁异步建连与并发合并：多个调用方复用同一在途建连 Future，消除 {@code synchronized(slot)} 持锁等待 500ms 阻塞。
     */
    private CompletableFuture<Channel> ensureChannelAsync(NodeSession session, ChannelSlot slot, String endpoint) {
        Channel existing = slot.channel;
        if (existing != null && existing.isActive() && endpoint.equals(slot.connectedEndpoint)) {
            return CompletableFuture.completedFuture(existing);
        }
        while (true) {
            PendingConnect current = slot.connecting.get();
            if (current != null && endpoint.equals(current.endpoint()) && !current.future().isDone()) {
                return current.future();
            }
            CompletableFuture<Channel> connectResult = new CompletableFuture<>();
            PendingConnect created = new PendingConnect(endpoint, connectResult);
            if (!slot.connecting.compareAndSet(current, created)) {
                continue;
            }
            // 二次检查避免与刚完成建连的线程竞态。
            Channel refreshed = slot.channel;
            if (refreshed != null && refreshed.isActive() && endpoint.equals(slot.connectedEndpoint)) {
                slot.connecting.compareAndSet(created, null);
                connectResult.complete(refreshed);
                return connectResult;
            }
            if (refreshed != null) {
                refreshed.close();
                slot.channel = null;
            }
            HostPort hostPort = HostPort.parse(endpoint);
            if (hostPort == null) {
                slot.connecting.compareAndSet(created, null);
                connectResult.complete(null);
                return connectResult;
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
                Timeout connectTimeout = timeoutWheel.newTimeout(timeout -> {
                    if (connectResult.complete(null)) {
                        slot.connecting.compareAndSet(created, null);
                        connectFuture.cancel(false);
                    }
                }, properties.getConnectTimeoutMs(), TimeUnit.MILLISECONDS);
                connectFuture.addListener((ChannelFuture future) -> {
                    connectTimeout.cancel();
                    if (future.isSuccess() && !closed && !connectResult.isDone()) {
                        Channel channel = future.channel();
                        slot.channel = channel;
                        slot.connectedEndpoint = endpoint;
                        slot.connecting.compareAndSet(created, null);
                        connectResult.complete(channel);
                        return;
                    }
                    if (future.isSuccess() && future.channel() != null) {
                        future.channel().close();
                    }
                    slot.connecting.compareAndSet(created, null);
                    connectResult.complete(null);
                });
                return connectResult;
            } catch (Exception exception) {
                slot.connecting.compareAndSet(created, null);
                log.debug("建立直连推流连接失败，gatewayNode={}, endpoint={}", session.gatewayNode, endpoint, exception);
                connectResult.complete(null);
                return connectResult;
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        closed = true;
        for (NodeSession session : nodeSessions.values()) {
            for (ChannelSlot slot : session.slots) {
                PendingConnect pending = slot.connecting.getAndSet(null);
                if (pending != null) {
                    pending.future().complete(null);
                }
                Channel ch = slot.channel;
                if (ch != null) {
                    ch.close();
                }
                failSlotInFlight(session, slot, new IllegalStateException("transport shutdown"));
            }
        }
        nodeSessions.clear();
        endpointCache.clear();
        timeoutWheel.stop();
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
            GatewayPushFrame frame = ProtoGatewayPushFrameMapper.parse(bytes);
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

    private record PendingConnect(String endpoint, CompletableFuture<Channel> future) {
    }

    private static final class ChannelSlot {
        private final ConcurrentHashMap<Long, CompletableFuture<GatewayPushFrame>> inFlight = new ConcurrentHashMap<>();
        private final AtomicReference<PendingConnect> connecting = new AtomicReference<>();
        private volatile Channel channel;
        private volatile String connectedEndpoint;
    }

    /** 单节点断路器请求许可状态（本地生命周期枚举，不进入持久化或 wire）。 */
    private enum CircuitPermit {
        CLOSED,
        HALF_OPEN_PROBE,
        REJECTED
    }

    private static final class NodeSession {
        private static final int AIMD_ADDITIVE_RECOVERY_STEP = 16;

        private final String gatewayNode;
        private final ChannelSlot[] slots;
        private final AtomicInteger inFlightCount = new AtomicInteger();
        private final AtomicInteger roundRobin = new AtomicInteger();
        private final AtomicInteger consecutiveTransportFailures = new AtomicInteger();
        private final AtomicInteger consecutiveTimeouts = new AtomicInteger();
        private final AtomicLong circuitOpenUntil = new AtomicLong();
        private final AtomicBoolean halfOpenProbeInFlight = new AtomicBoolean();
        private final AtomicInteger effectiveInFlightLimit;

        private NodeSession(String gatewayNode, int channelsPerNode, int maxInFlightPerNode) {
            this.gatewayNode = gatewayNode;
            int size = Math.max(1, channelsPerNode);
            this.slots = new ChannelSlot[size];
            for (int i = 0; i < size; i++) {
                this.slots[i] = new ChannelSlot();
            }
            this.effectiveInFlightLimit = new AtomicInteger(Math.max(64, maxInFlightPerNode));
        }

        ChannelSlot selectSlot(String routeKey) {
            return slots[slotIndex(routeKey)];
        }

        int slotIndex(String routeKey) {
            if (slots.length == 1) {
                return 0;
            }
            return (routeKey != null && !routeKey.isBlank())
                    ? Math.floorMod(routeKey.hashCode(), slots.length)
                    : Math.floorMod(roundRobin.getAndIncrement(), slots.length);
        }

        int effectiveInFlightLimit() {
            return effectiveInFlightLimit.get();
        }

        long remainingCircuitOpenMillis(long now) {
            long openUntil = circuitOpenUntil.get();
            if (openUntil <= 0L) {
                return 0L;
            }
            return Math.max(0L, openUntil - now);
        }

        /**
         * CLOSED 状态直接放行；OPEN 窗口内全部拒绝；窗口到期后仅放行单个 HALF_OPEN 探活帧避免惊群。
         */
        CircuitPermit tryAcquireCircuitPermit(long now) {
            long openUntil = circuitOpenUntil.get();
            if (openUntil <= 0L) {
                return CircuitPermit.CLOSED;
            }
            if (now < openUntil) {
                return CircuitPermit.REJECTED;
            }
            if (halfOpenProbeInFlight.compareAndSet(false, true)) {
                return CircuitPermit.HALF_OPEN_PROBE;
            }
            return CircuitPermit.REJECTED;
        }

        void releaseHalfOpenProbeWithoutOutcome() {
            halfOpenProbeInFlight.set(false);
        }

        void recordSuccess(GatewayPushClientProperties properties, boolean halfOpenProbe) {
            consecutiveTransportFailures.set(0);
            consecutiveTimeouts.set(0);
            if (halfOpenProbe) {
                circuitOpenUntil.set(0L);
                halfOpenProbeInFlight.set(false);
            }
            int maxLimit = properties.getMaxInFlightPerNode();
            effectiveInFlightLimit.updateAndGet(cur -> Math.min(maxLimit, cur + AIMD_ADDITIVE_RECOVERY_STEP));
        }

        /**
         * 链路/通道故障按常规阈值快速熔断；HALF_OPEN 探活失败立即续期熔断窗口。
         */
        void recordTransportFailure(GatewayPushClientProperties properties, boolean halfOpenProbe) {
            if (halfOpenProbe) {
                circuitOpenUntil.set(System.currentTimeMillis() + properties.getCircuitBreakerOpenMs());
                halfOpenProbeInFlight.set(false);
                consecutiveTransportFailures.set(0);
                consecutiveTimeouts.set(0);
                return;
            }
            if (consecutiveTransportFailures.incrementAndGet() >= properties.getCircuitBreakerFailureThreshold()) {
                circuitOpenUntil.set(System.currentTimeMillis() + properties.getCircuitBreakerOpenMs());
                consecutiveTransportFailures.set(0);
                consecutiveTimeouts.set(0);
            }
        }

        /**
         * 单帧超时属于下游背压：先按 AIMD 乘性减半在途并发上限，仅持续超时达到更高阈值才触发熔断。
         */
        void recordTimeoutFailure(GatewayPushClientProperties properties, boolean halfOpenProbe) {
            int floor = Math.max(64, properties.getMaxInFlightPerNode() / 16);
            effectiveInFlightLimit.updateAndGet(cur -> Math.max(floor, cur / 2));
            if (halfOpenProbe) {
                circuitOpenUntil.set(System.currentTimeMillis() + properties.getCircuitBreakerOpenMs());
                halfOpenProbeInFlight.set(false);
                consecutiveTimeouts.set(0);
                return;
            }
            if (consecutiveTimeouts.incrementAndGet() >= properties.getTimeoutCircuitBreakerFailureThreshold()) {
                circuitOpenUntil.set(System.currentTimeMillis() + properties.getCircuitBreakerOpenMs());
                consecutiveTimeouts.set(0);
                consecutiveTransportFailures.set(0);
            }
        }
    }
}
