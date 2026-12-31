package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.kqueue.KQueue;
import io.netty.channel.kqueue.KQueueIoHandler;
import io.netty.channel.kqueue.KQueueServerSocketChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.SingleThreadEventExecutor;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.stereotype.Component;

/**
 * 网关 Netty 传输层共享设施。
 * 负责原生传输自动探测（Linux 优先 {@code Epoll} 与 {@code SO_REUSEPORT}，macOS 优先 {@code KQueue}，其余回退 {@code NIO}），
 * 并由 TCP 与 WebSocket 共享同一组 boss/worker {@link EventLoopGroup}。
 *
 * @author xxxcrel
 */
@Component
public class NettyTransportSupport {

    private static final Logger log = CommonLoggers.POSTOFFICE;

    /**
     * 网关 Netty 传输模式。本地枚举，不作为持久化或 wire code。
     */
    public enum TransportMode {
        EPOLL,
        KQUEUE,
        NIO
    }

    private final TransportMode mode;
    private final int bossThreads;
    private final int workerThreads;
    private volatile EventLoopGroup bossGroup;
    private volatile EventLoopGroup workerGroup;

    public NettyTransportSupport(PostOfficeProperties properties) {
        this.mode = detectTransportMode();
        this.bossThreads = Math.max(1, Math.max(
                properties.getTcp().getBossThreads(),
                properties.getWebsocket().getBossThreads()));
        this.workerThreads = Math.max(1, Math.max(
                properties.getTcp().getActualWorkerThreads(),
                properties.getWebsocket().getActualWorkerThreads()));
        ImMetrics.registerNettyMemoryGauges(
                () -> PooledByteBufAllocator.DEFAULT.metric().usedDirectMemory(),
                () -> PooledByteBufAllocator.DEFAULT.metric().usedHeapMemory());
        ImMetrics.registerEventLoopGauges(
                mode.name().toLowerCase(),
                () -> workerThreads,
                this::pendingWorkerTasks);
    }

    public int pendingWorkerTasks() {
        EventLoopGroup group = workerGroup;
        if (group == null) {
            return 0;
        }
        int total = 0;
        for (EventExecutor executor : group) {
            if (executor instanceof SingleThreadEventExecutor single) {
                total += Math.max(0, single.pendingTasks());
            }
        }
        return total;
    }

    public TransportMode transportMode() {
        return mode;
    }

    public Class<? extends ServerChannel> serverChannelClass() {
        return switch (mode) {
            case EPOLL -> EpollServerSocketChannel.class;
            case KQUEUE -> KQueueServerSocketChannel.class;
            case NIO -> NioServerSocketChannel.class;
        };
    }

    public synchronized EventLoopGroup bossGroup() {
        if (bossGroup == null || bossGroup.isShuttingDown()) {
            bossGroup = createEventLoopGroup(bossThreads, "postoffice-boss");
        }
        return bossGroup;
    }

    public synchronized EventLoopGroup workerGroup() {
        if (workerGroup == null || workerGroup.isShuttingDown()) {
            workerGroup = createEventLoopGroup(workerThreads, "postoffice-io");
        }
        return workerGroup;
    }

    /** 创建与当前传输模式一致的独立 EventLoopGroup，用于隔离内网直推与公网长连接 I/O。 */
    public EventLoopGroup createDedicatedEventLoopGroup(int threads, String poolName) {
        return createEventLoopGroup(Math.max(1, threads), poolName);
    }

    /**
     * 在原生 Epoll 模式下启用 {@code SO_REUSEPORT}，其余传输模式自动跳过。
     */
    public void configureNativeOptions(ServerBootstrap bootstrap) {
        if (mode == TransportMode.EPOLL) {
            bootstrap.option(EpollChannelOption.SO_REUSEPORT, true);
        }
    }

    @PreDestroy
    public synchronized void shutdown() {
        if (workerGroup != null) {
            workerGroup.shutdownGracefully();
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully();
        }
        log.info("event=netty_event_loop_shutdown mode={}", mode);
    }

    private EventLoopGroup createEventLoopGroup(int threads, String poolName) {
        DefaultThreadFactory threadFactory = new DefaultThreadFactory(poolName, true);
        return switch (mode) {
            case EPOLL -> new MultiThreadIoEventLoopGroup(threads, threadFactory, EpollIoHandler.newFactory());
            case KQUEUE -> new MultiThreadIoEventLoopGroup(threads, threadFactory, KQueueIoHandler.newFactory());
            case NIO -> new MultiThreadIoEventLoopGroup(threads, threadFactory, NioIoHandler.newFactory());
        };
    }

    private static TransportMode detectTransportMode() {
        if (Epoll.isAvailable()) {
            return TransportMode.EPOLL;
        }
        if (KQueue.isAvailable()) {
            return TransportMode.KQUEUE;
        }
        return TransportMode.NIO;
    }
}
