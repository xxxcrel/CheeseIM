package com.cheeseocean.im.postoffice.kickoff;

import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.core.gateway.AsyncGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;

/**
 * 跨节点踢线命令发布器。
 *
 * <p>通过网关直连推流通道（{@link GatewayPushTransport} / {@link AsyncGatewayPushTransport}）
 * 同步或异步向持有目标连接的 postoffice 节点下发踢线指令。</p>
 *
 * @author xxxcrel
 */
@Component
public class NodeCommandPublisher {

    private static final Logger log = CommonLoggers.POSTOFFICE;

    private final GatewayPushTransport gatewayPushTransport;

    public NodeCommandPublisher(ObjectProvider<GatewayPushTransport> gatewayPushTransportProvider) {
        this.gatewayPushTransport = gatewayPushTransportProvider.getIfAvailable();
    }

    /**
     * 异步向目标 postoffice 节点下发踢线指令，供多连接驱逐场景并行派发。
     */
    public CompletableFuture<Boolean> publishKickoffAsync(String gatewayNode, KickoffCommand command) {
        if (!canDispatch(gatewayNode, command)) {
            return CompletableFuture.completedFuture(false);
        }
        if (gatewayPushTransport instanceof AsyncGatewayPushTransport asyncTransport) {
            return asyncTransport.pushKickoffAsync(gatewayNode, command)
                    .handle((result, throwable) ->
                            handleDispatchResult(gatewayNode, command, result, throwable));
        }
        return CompletableFuture.completedFuture(publishKickoff(gatewayNode, command));
    }

    public boolean publishKickoff(String gatewayNode, KickoffCommand command) {
        if (!canDispatch(gatewayNode, command)) {
            return false;
        }
        try {
            return handleDispatchResult(
                    gatewayNode, command, gatewayPushTransport.pushKickoff(gatewayNode, command), null);
        } catch (Exception e) {
            return handleDispatchResult(gatewayNode, command, null, e);
        }
    }

    private boolean canDispatch(String gatewayNode, KickoffCommand command) {
        if (gatewayNode == null || gatewayNode.isBlank() || command == null) {
            return false;
        }
        if (gatewayPushTransport == null || !gatewayPushTransport.isAvailable()) {
            log.warn("event=kickoff_transport_unavailable nodeId={} userId={} sessionId={}",
                    gatewayNode, command.getUserId(), command.getSessionId());
            return false;
        }
        return true;
    }

    private boolean handleDispatchResult(
            String gatewayNode,
            KickoffCommand command,
            GatewayPushResult result,
            Throwable throwable) {
        if (throwable != null) {
            log.error("event=kickoff_push_failed nodeId={} userId={} sessionId={}",
                    gatewayNode, command.getUserId(), command.getSessionId(),
                    SafeLogSanitizer.sanitizeThrowable(throwable));
            return false;
        }
        if (result != null && result.isDelivered()) {
            return true;
        }
        log.warn("event=kickoff_direct_failed nodeId={} userId={} sessionId={} detail={}",
                gatewayNode, command.getUserId(), command.getSessionId(),
                result == null ? "null" : SafeLogSanitizer.sanitizeIdentifier(result.detail()));
        return false;
    }
}
