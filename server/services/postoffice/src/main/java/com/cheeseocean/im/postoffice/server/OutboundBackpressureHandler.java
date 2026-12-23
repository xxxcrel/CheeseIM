package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.common.core.metrics.ImMetrics;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;

import java.io.IOException;

/**
 * 在 EventLoop 中统一保护业务响应与在线投递，慢读连接不能继续积压出站消息。
 *
 * <p>无实例状态，标记 {@code @Sharable} 供所有连接共享单例，降低单节点十万连接对象开销。</p>
 *
 * @author xxxcrel
 */
@ChannelHandler.Sharable
final class OutboundBackpressureHandler extends ChannelOutboundHandlerAdapter {

    /** 不可写时失败关闭，由客户端重连补齐，禁止再写错误响应形成递归积压。 */
    @Override
    public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
        if (!ctx.channel().isActive() || !ctx.channel().isWritable()) {
            ReferenceCountUtil.release(message);
            ImMetrics.gatewayEvent("outbound_unwritable");
            promise.tryFailure(new IOException("Channel unavailable for outbound write"));
            ctx.close();
            return;
        }
        ctx.write(message, promise);
    }
}
