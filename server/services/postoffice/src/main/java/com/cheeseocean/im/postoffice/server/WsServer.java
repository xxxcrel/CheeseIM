package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.codec.http.websocketx.extensions.compression.WebSocketServerCompressionHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.timeout.IdleStateHandler;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * 基于 Netty 的 WebSocket 长连接服务端，承载二进制 Protobuf 帧。
 *
 * @author xxxcrel
 */
@Component
public class WsServer extends AbstractNettyGatewayServer {

    private final WsServerHandler wsServerHandler;

    public WsServer(
            PostOfficeProperties serverProperties,
            WsServerHandler wsServerHandler,
            NettyTransportSupport transportSupport) {
        super(serverProperties, transportSupport);
        this.wsServerHandler = wsServerHandler;
    }

    @Override
    protected String serverName() {
        return "WebSocket";
    }

    @Override
    protected boolean isEnabled() {
        return serverProperties.getWebsocket().isEnabled();
    }

    @Override
    protected PostOfficeProperties.BaseTransportConfig transportConfig() {
        return serverProperties.getWebsocket();
    }

    @Override
    protected ChannelInitializer<SocketChannel> createChannelInitializer(SslContext sslContext) {
        return new WsChannelInitializer(sslContext);
    }

    @Override
    protected void logStarted() {
        PostOfficeProperties.WebSocketConfig websocketConfig = serverProperties.getWebsocket();
        log.info("event=ws_server_listening scheme={} port={} path={} transport={} workers={} maxConn={}",
                websocketConfig.getSsl().isEnabled() ? "wss" : "ws",
                websocketConfig.getPort(),
                websocketConfig.getPath(),
                transportSupport.transportMode(),
                websocketConfig.getActualWorkerThreads(),
                serverProperties.getConnection().getMaxConnections());
    }

    class WsChannelInitializer extends ChannelInitializer<SocketChannel> {

        private final SslContext sslContext;

        WsChannelInitializer(SslContext sslContext) {
            this.sslContext = sslContext;
        }

        @Override
        protected void initChannel(SocketChannel ch) throws Exception {
            PostOfficeProperties.WebSocketConfig websocketConfig = serverProperties.getWebsocket();
            ChannelPipeline pipeline = ch.pipeline();

            if (sslContext != null) {
                pipeline.addLast("ssl", sslContext.newHandler(ch.alloc()));
            }

            pipeline.addLast("http-codec", new HttpServerCodec());
            pipeline.addLast("http-aggregator", new HttpObjectAggregator(websocketConfig.getMaxFrameLength()));

            // 仅在显式开启时启用 permessage-deflate，避免默认每连接分配 64-256KB zlib 压缩窗口。
            if (websocketConfig.isCompressionEnabled()) {
                pipeline.addLast("websocket-compression",
                        new WebSocketServerCompressionHandler(websocketConfig.getMaxFrameLength()));
            }

            pipeline.addLast("websocket-protocol",
                    new WebSocketServerProtocolHandler(websocketConfig.getPath(),
                            null,
                            true,
                            websocketConfig.getMaxFrameLength()));

            pipeline.addLast("idle-state",
                    new IdleStateHandler(websocketConfig.getIdleTimeout(),
                            websocketConfig.getIdleTimeout(),
                            websocketConfig.getIdleTimeout(),
                            TimeUnit.SECONDS));

            // 无状态 @Sharable 处理器在全连接间单例复用
            pipeline.addLast("outbound-backpressure", sharedBackpressureHandler);
            pipeline.addLast("websocket-handler", wsServerHandler);

            log.debug("event=ws_pipeline_initialized remote={}", ch.remoteAddress());
        }
    }
}
