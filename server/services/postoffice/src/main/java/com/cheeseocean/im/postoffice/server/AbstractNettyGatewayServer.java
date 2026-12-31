package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.SelfSignedCertificate;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.boot.CommandLineRunner;

import java.io.File;

/**
 * Netty 长连接网关服务端公共基类，统一传输引导配置、SSL 上下文初始化与优雅停机生命周期。
 *
 * @author xxxcrel
 */
public abstract class AbstractNettyGatewayServer implements CommandLineRunner {

    protected static final Logger log = CommonLoggers.POSTOFFICE;

    protected final PostOfficeProperties serverProperties;
    protected final NettyTransportSupport transportSupport;
    protected final OutboundBackpressureHandler sharedBackpressureHandler = new OutboundBackpressureHandler();
    private ChannelFuture channelFuture;

    protected AbstractNettyGatewayServer(
            PostOfficeProperties serverProperties,
            NettyTransportSupport transportSupport) {
        this.serverProperties = serverProperties;
        this.transportSupport = transportSupport;
    }

    /** 协议服务端名称，用于生命周期日志。 */
    protected abstract String serverName();

    /** 当前协议监听是否启用。 */
    protected abstract boolean isEnabled();

    /** 返回当前协议对应的传输配置。 */
    protected abstract PostOfficeProperties.BaseTransportConfig transportConfig();

    /** 创建绑定协议管线的通道初始化器。 */
    protected abstract ChannelInitializer<SocketChannel> createChannelInitializer(SslContext sslContext);

    /** 端口绑定成功后输出协议监听日志。 */
    protected abstract void logStarted();

    @Override
    public void run(String... args) throws Exception {
        if (isEnabled()) {
            start();
        } else {
            log.info("event=gateway_server_disabled server={}", serverName());
        }
    }

    public void start() throws Exception {
        PostOfficeProperties.BaseTransportConfig config = transportConfig();
        log.debug("event=gateway_server_starting server={} port={}", serverName(), config.getPort());

        SslContext sslContext = initSslContext(config.getSsl());

        try {
            ServerBootstrap bootstrap = new ServerBootstrap();
            bootstrap.group(transportSupport.bossGroup(), transportSupport.workerGroup())
                    .channel(transportSupport.serverChannelClass())
                    .childHandler(createChannelInitializer(sslContext))
                    .option(ChannelOption.SO_BACKLOG, config.getBacklog())
                    .option(ChannelOption.SO_REUSEADDR, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, config.isKeepAlive())
                    .childOption(ChannelOption.TCP_NODELAY, config.isTcpNoDelay())
                    .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(
                            config.getWriteBufferLowWaterMark(),
                            config.getWriteBufferHighWaterMark()));
            transportSupport.configureNativeOptions(bootstrap);
            if (config.getReceiveBufferSize() > 0) {
                bootstrap.childOption(ChannelOption.SO_RCVBUF, config.getReceiveBufferSize());
            }
            if (config.getSendBufferSize() > 0) {
                bootstrap.childOption(ChannelOption.SO_SNDBUF, config.getSendBufferSize());
            }

            channelFuture = bootstrap.bind(config.getPort()).sync();
            logStarted();
        } catch (Exception e) {
            log.error("event=gateway_server_start_failed server={} port={}",
                    serverName(), config.getPort(), SafeLogSanitizer.sanitizeThrowable(e));
            shutdown();
            throw e;
        }
    }

    @PreDestroy
    public void shutdown() {
        log.info("event=gateway_server_stopping server={}", serverName());
        try {
            if (channelFuture != null) {
                channelFuture.channel().close().sync();
            }
        } catch (InterruptedException e) {
            log.warn("event=gateway_server_close_interrupted server={}",
                    serverName(), SafeLogSanitizer.sanitizeThrowable(e));
            Thread.currentThread().interrupt();
        }
        log.info("event=gateway_server_stopped server={}", serverName());
    }

    private SslContext initSslContext(PostOfficeProperties.SslConfig sslConfig) throws Exception {
        if (!sslConfig.isEnabled()) {
            log.debug("event=gateway_ssl_disabled server={}", serverName());
            return null;
        }
        try {
            if (sslConfig.getCertPath().isEmpty() || sslConfig.getKeyPath().isEmpty()) {
                // 未配置证书路径时生成自签名证书，仅限开发测试环境使用。
                log.warn("event=gateway_ssl_self_signed server={}", serverName());
                @SuppressWarnings("deprecation")
                SelfSignedCertificate ssc = new SelfSignedCertificate();
                return SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey()).build();
            }
            log.info("event=gateway_ssl_cert_loaded server={} cert={} key={}",
                    serverName(), sslConfig.getCertPath(), sslConfig.getKeyPath());
            return SslContextBuilder
                    .forServer(new File(sslConfig.getCertPath()), new File(sslConfig.getKeyPath()))
                    .build();
        } catch (Exception e) {
            log.error("event=gateway_ssl_init_failed server={}",
                    serverName(), SafeLogSanitizer.sanitizeThrowable(e));
            throw e;
        }
    }
}
