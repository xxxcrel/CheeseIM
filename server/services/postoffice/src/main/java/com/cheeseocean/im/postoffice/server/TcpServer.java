package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.postoffice.codec.TcpEnvelopeDecoder;
import com.cheeseocean.im.postoffice.codec.TcpEnvelopeEncoder;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.timeout.IdleStateHandler;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * 基于 Netty 的 TCP 长连接服务端，承载自定义二进制协议帧。
 *
 * @author xxxcrel
 */
@Component
@Order(2) // 在 WsServer 之后启动
public class TcpServer extends AbstractNettyGatewayServer {

    private final TcpServerHandler tcpServerHandler;
    private final TcpEnvelopeEncoder sharedTcpEncoder = new TcpEnvelopeEncoder();

    public TcpServer(
            PostOfficeProperties serverProperties,
            TcpServerHandler tcpServerHandler,
            NettyTransportSupport transportSupport) {
        super(serverProperties, transportSupport);
        this.tcpServerHandler = tcpServerHandler;
    }

    @Override
    protected String serverName() {
        return "TCP";
    }

    @Override
    protected boolean isEnabled() {
        return serverProperties.getTcp().isEnabled();
    }

    @Override
    protected PostOfficeProperties.BaseTransportConfig transportConfig() {
        return serverProperties.getTcp();
    }

    @Override
    protected ChannelInitializer<SocketChannel> createChannelInitializer(SslContext sslContext) {
        return new TcpChannelInitializer(sslContext);
    }

    @Override
    protected void logStarted() {
        PostOfficeProperties.TcpConfig tcpConfig = serverProperties.getTcp();
        log.info("event=tcp_server_listening port={} transport={} ssl={} workers={}",
                tcpConfig.getPort(),
                transportSupport.transportMode(),
                tcpConfig.getSsl().isEnabled(),
                tcpConfig.getActualWorkerThreads());
    }

    /**
     * TCP 连接通道初始化器，负责装配 SSL、空闲检测、编解码与业务处理管线。
     */
    public class TcpChannelInitializer extends ChannelInitializer<SocketChannel> {

        private final SslContext sslContext;

        public TcpChannelInitializer(SslContext sslContext) {
            this.sslContext = sslContext;
        }

        @Override
        protected void initChannel(SocketChannel ch) throws Exception {
            PostOfficeProperties.TcpConfig tcpConfig = serverProperties.getTcp();
            ChannelPipeline pipeline = ch.pipeline();

            if (tcpConfig.getSsl().isEnabled() && sslContext != null) {
                pipeline.addLast("ssl", sslContext.newHandler(ch.alloc()));
                log.debug("event=tcp_ssl_handler_added remote={}", ch.remoteAddress());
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

            log.debug("event=tcp_pipeline_initialized remote={}", ch.remoteAddress());
        }
    }
}
