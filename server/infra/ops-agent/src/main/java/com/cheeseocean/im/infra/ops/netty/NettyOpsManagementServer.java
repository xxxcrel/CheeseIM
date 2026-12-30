package com.cheeseocean.im.infra.ops.netty;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.kqueue.KQueue;
import io.netty.channel.kqueue.KQueueIoHandler;
import io.netty.channel.kqueue.KQueueServerSocketChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.util.concurrent.DefaultThreadFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.env.Environment;

import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 统一承载所有业务服务管理端口的轻量 Netty 运维管理 HTTP 服务器。
 *
 * <p>仅占用极简事件循环线程（1 boss + 2 worker，使用 Netty 4.2 {@link MultiThreadIoEventLoopGroup}），
 * 请求业务处理分发到 JDK 虚拟线程执行器，避免探针/诊断操作阻塞 Netty I/O 线程。
 * 生命周期 {@code phase = Integer.MIN_VALUE + 1000}，确保停机时晚于
 * {@link com.cheeseocean.im.infra.ops.LifecycleController} 关闭，
 * 排空期间管理端口仍可持续响应 {@code /ops/node} 与 {@code /actuator/health/readiness}。</p>
 *
 * @author xxxcrel
 */
public class NettyOpsManagementServer implements SmartLifecycle {

    public static final int LIFECYCLE_PHASE = Integer.MIN_VALUE + 1000;
    private static final int MAX_CONTENT_LENGTH_BYTES = 1024 * 1024;
    private static final int BOSS_THREADS = 1;
    private static final int WORKER_THREADS = 2;

    private final Environment environment;
    private final NettyOpsHttpHandler httpHandler;
    private final ExecutorService dispatchExecutor;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;
    private volatile int boundPort = -1;
    private volatile boolean running;

    public NettyOpsManagementServer(
            Environment environment,
            NettyOpsHttpHandler httpHandler,
            ExecutorService dispatchExecutor) {
        this.environment = environment;
        this.httpHandler = httpHandler;
        this.dispatchExecutor = dispatchExecutor;
    }

    public static ExecutorService newDispatchExecutor() {
        return Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("ops-mgmt-vt-", 0).factory());
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        Integer configuredPort = resolveManagementPort();
        if (configuredPort == null || configuredPort < 0) {
            CommonLoggers.OPS.info("Netty ops management server disabled (management.server.port={})", configuredPort);
            return;
        }

        String bindAddress = environment.getProperty("management.server.address");
        InetSocketAddress socketAddress = (bindAddress == null || bindAddress.isBlank())
                ? new InetSocketAddress(configuredPort)
                : new InetSocketAddress(bindAddress.trim(), configuredPort);

        String transportName;
        Class<? extends ServerChannel> channelClass;
        DefaultThreadFactory bossFactory = new DefaultThreadFactory("ops-mgmt-boss", true);
        DefaultThreadFactory workerFactory = new DefaultThreadFactory("ops-mgmt-worker", true);
        if (Epoll.isAvailable()) {
            transportName = "epoll";
            channelClass = EpollServerSocketChannel.class;
            this.bossGroup = new MultiThreadIoEventLoopGroup(BOSS_THREADS, bossFactory, EpollIoHandler.newFactory());
            this.workerGroup = new MultiThreadIoEventLoopGroup(WORKER_THREADS, workerFactory, EpollIoHandler.newFactory());
        } else if (KQueue.isAvailable()) {
            transportName = "kqueue";
            channelClass = KQueueServerSocketChannel.class;
            this.bossGroup = new MultiThreadIoEventLoopGroup(BOSS_THREADS, bossFactory, KQueueIoHandler.newFactory());
            this.workerGroup = new MultiThreadIoEventLoopGroup(WORKER_THREADS, workerFactory, KQueueIoHandler.newFactory());
        } else {
            transportName = "nio";
            channelClass = NioServerSocketChannel.class;
            this.bossGroup = new MultiThreadIoEventLoopGroup(BOSS_THREADS, bossFactory, NioIoHandler.newFactory());
            this.workerGroup = new MultiThreadIoEventLoopGroup(WORKER_THREADS, workerFactory, NioIoHandler.newFactory());
        }

        try {
            ServerBootstrap bootstrap = new ServerBootstrap()
                    .group(bossGroup, workerGroup)
                    .channel(channelClass)
                    .option(ChannelOption.SO_BACKLOG, 128)
                    .option(ChannelOption.SO_REUSEADDR, true)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast("httpCodec", new HttpServerCodec());
                            ch.pipeline().addLast("httpAggregator", new HttpObjectAggregator(MAX_CONTENT_LENGTH_BYTES));
                            ch.pipeline().addLast("opsHttpHandler", httpHandler);
                        }
                    });
            this.serverChannel = bootstrap.bind(socketAddress).sync().channel();
            this.boundPort = ((InetSocketAddress) serverChannel.localAddress()).getPort();
            this.running = true;
            CommonLoggers.OPS.info(
                    "Netty ops management server started: address={}, port={}, transport={}",
                    socketAddress.getHostString(), boundPort, transportName);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            shutdownResources();
            throw new IllegalStateException("Interrupted while starting Netty ops management server", ex);
        } catch (RuntimeException ex) {
            shutdownResources();
            throw ex;
        }
    }

    @Override
    public synchronized void stop() {
        if (!running && serverChannel == null) {
            return;
        }
        int port = this.boundPort;
        running = false;
        boundPort = -1;
        shutdownResources();
        CommonLoggers.OPS.info("Netty ops management server stopped: port={}", port);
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

    /**
     * 返回实际绑定的监听端口（未启动时为 {@code -1}）。
     */
    public int getBoundPort() {
        return boundPort;
    }

    private Integer resolveManagementPort() {
        String raw = environment.getProperty("management.server.port");
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid management.server.port: " + raw, ex);
        }
    }

    private void shutdownResources() {
        if (serverChannel != null) {
            serverChannel.close().syncUninterruptibly();
            serverChannel = null;
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            workerGroup = null;
        }
        dispatchExecutor.shutdown();
    }
}
