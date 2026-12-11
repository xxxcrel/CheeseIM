package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.postoffice.codec.TcpEnvelopeDecoder;
import com.cheeseocean.im.postoffice.codec.TcpEnvelopeEncoder;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.SelfSignedCertificate;
import io.netty.handler.timeout.IdleStateHandler;
import org.slf4j.Logger;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.TimeUnit;

/**
 * 基于 Netty 的 TCP 长连接服务端，承载自定义二进制协议帧。
 *
 * @author xxxcrel
 */
@Component
@Order(2) // 在 WsServer 之后启动
public class TcpServer implements CommandLineRunner, Server {

    private static final Logger logger = CommonLoggers.POSTOFFICE;

    private final ServerProperties serverProperties;
    private final ConnectionManager connectionManager;
    private final TcpServerHandler tcpServerHandler;
    private final NettyTransportSupport transportSupport;
    private final TcpEnvelopeEncoder sharedTcpEncoder = new TcpEnvelopeEncoder();
    private final OutboundBackpressureHandler sharedBackpressureHandler = new OutboundBackpressureHandler();
    private ServerProperties.TcpConfig tcpConfig;
    private ChannelFuture channelFuture;
    private long startTime;

    public TcpServer(
            ServerProperties serverProperties,
            ConnectionManager connectionManager,
            TcpServerHandler tcpServerHandler,
            NettyTransportSupport transportSupport) {
        this.serverProperties = serverProperties;
        this.connectionManager = connectionManager;
        this.tcpServerHandler = tcpServerHandler;
        this.transportSupport = transportSupport;
    }

    @Override
    public void run(String... args) throws Exception {
        tcpConfig = serverProperties.getTcp();
        if (tcpConfig.isEnabled()) {
            start();
        } else {
            logger.info("TCP Server is disabled");
        }
    }

    public void start() throws Exception {
        logger.info("Starting TCP Server on port: {}", tcpConfig.getPort());

        TcpChannelInitializer channelInitializer = new TcpChannelInitializer();
        channelInitializer.initSslContext();

        try {
            ServerBootstrap bootstrap = new ServerBootstrap();
            bootstrap.group(transportSupport.bossGroup(), transportSupport.workerGroup())
                    .channel(transportSupport.serverChannelClass())
                    .childHandler(channelInitializer)
                    .option(ChannelOption.SO_BACKLOG, tcpConfig.getBacklog())
                    .option(ChannelOption.SO_REUSEADDR, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, tcpConfig.isKeepAlive())
                    .childOption(ChannelOption.TCP_NODELAY, tcpConfig.isTcpNoDelay())
                    .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(
                            tcpConfig.getWriteBufferLowWaterMark(),
                            tcpConfig.getWriteBufferHighWaterMark()));
            transportSupport.configureNativeOptions(bootstrap);
            if (tcpConfig.getReceiveBufferSize() > 0) {
                bootstrap.childOption(ChannelOption.SO_RCVBUF, tcpConfig.getReceiveBufferSize());
            }
            if (tcpConfig.getSendBufferSize() > 0) {
                bootstrap.childOption(ChannelOption.SO_SNDBUF, tcpConfig.getSendBufferSize());
            }

            startTime = System.currentTimeMillis();
            channelFuture = bootstrap.bind(tcpConfig.getPort()).sync();

            logger.info("TCP Server started successfully on port: {} (transport={})",
                    tcpConfig.getPort(), transportSupport.transportMode());
            logger.info("TCP Server configuration: bossThreads={}, workerThreads={}, backlog={}",
                    tcpConfig.getBossThreads(),
                    tcpConfig.getActualWorkerThreads(),
                    tcpConfig.getBacklog());

        } catch (Exception e) {
            logger.error("Failed to start TCP Server on port: {}", tcpConfig.getPort(), e);
            shutdown();
            throw e;
        }
    }

    @PreDestroy
    public void shutdown() {
        logger.info("Shutting down TCP Server...");

        try {
            if (channelFuture != null) {
                channelFuture.channel().close().sync();
            }
        } catch (InterruptedException e) {
            logger.warn("Interrupted while closing TCP server channel", e);
            Thread.currentThread().interrupt();
        }

        logger.info("TCP Server shutdown completed");
    }

    /**
     * TCP 连接通道初始化器，负责装配 SSL、空闲检测、编解码与业务处理管线。
     */
    public class TcpChannelInitializer extends ChannelInitializer<SocketChannel> {

        private static final Logger logger = CommonLoggers.POSTOFFICE;

        private SslContext sslContext;

        public void initSslContext() throws Exception {
            ServerProperties.TcpConfig tcpConfig = serverProperties.getTcp();
            ServerProperties.SslConfig sslConfig = tcpConfig.getSsl();

            if (!sslConfig.isEnabled()) {
                logger.info("TCP SSL is disabled");
                return;
            }

            try {
                if (sslConfig.getCertPath().isEmpty() || sslConfig.getKeyPath().isEmpty()) {
                    // 未配置证书路径时生成自签名证书，仅限开发测试环境使用。
                    logger.warn("Using self-signed certificate for TCP SSL (NOT for production!)");
                    @SuppressWarnings("deprecation")
                    SelfSignedCertificate ssc = new SelfSignedCertificate();
                    sslContext = SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey()).build();
                } else {
                    logger.info("Using certificate files for TCP SSL: cert={}, key={}",
                            sslConfig.getCertPath(),
                            sslConfig.getKeyPath());
                    sslContext = SslContextBuilder
                            .forServer(new java.io.File(sslConfig.getCertPath()), new java.io.File(sslConfig.getKeyPath()))
                            .build();
                }

                logger.info("TCP SSL context initialized successfully");

            } catch (Exception e) {
                logger.error("Failed to initialize TCP SSL context", e);
                throw e;
            }
        }

        @Override
        protected void initChannel(SocketChannel ch) throws Exception {
            ServerProperties.TcpConfig tcpConfig = serverProperties.getTcp();
            ChannelPipeline            pipeline  = ch.pipeline();

            if (tcpConfig.getSsl().isEnabled() && sslContext != null) {
                pipeline.addLast("ssl", sslContext.newHandler(ch.alloc()));
                logger.debug("Added SSL handler to TCP pipeline for {}", ch.remoteAddress());
            }

            pipeline.addLast("idle-state",
                    new IdleStateHandler(tcpConfig.getIdleTimeout(),
                            tcpConfig.getIdleTimeout(),
                            tcpConfig.getIdleTimeout(),
                            TimeUnit.SECONDS));

            pipeline.addLast("tcp-decoder", new TcpEnvelopeDecoder(tcpConfig.getMaxFrameLength()));
            // 无状态 @Sharable 处理器在全连接间单例复用
            pipeline.addLast("tcp-encoder", sharedTcpEncoder);
            pipeline.addLast("outbound-backpressure", sharedBackpressureHandler);
            pipeline.addLast("tcp-handler", tcpServerHandler);

            logger.debug("TCP channel pipeline initialized for {}", ch.remoteAddress());
        }

    }
}
