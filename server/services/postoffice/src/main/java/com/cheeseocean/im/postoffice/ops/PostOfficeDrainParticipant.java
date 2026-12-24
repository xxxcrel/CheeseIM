package com.cheeseocean.im.postoffice.ops;

import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.common.api.enums.GoawayReasonEnum;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.node.DrainParticipant;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * {@code postoffice} 长连接网关排空参与者。
 *
 * <p>进入 {@code DRAINING} 后以 200ms 节拍分批向存量活跃连接发送 {@code SERVER_GOAWAY(38)}（相对毫秒
 * {@code deadline_in_ms}），客户端在随机抖动窗口内平滑重连至健康网关；停机收尾阶段关闭残余连接。</p>
 *
 * @author xxxcrel
 */
@Component
@RequiredArgsConstructor
public class PostOfficeDrainParticipant implements DrainParticipant {

    private static final Logger log = CommonLoggers.POSTOFFICE;
    private static final int DEFAULT_BATCH_SIZE = 500;
    private static final long TICK_MS = 200L;

    private final ConnectionManager connectionManager;

    @Override
    public String name() {
        return OpsConstants.DRAIN_POSTOFFICE_CONNECTIONS;
    }

    @Override
    public int order() {
        return 10;
    }

    @Override
    public void onDrainStart(Duration deadline) {
        long deadlineMs = Math.max(5_000L, deadline.toMillis());
        long delayMinMs = 500L;
        long delayMaxMs = Math.min(15_000L, Math.max(2_000L, deadlineMs / 3));
        List<UserConnection> snapshot = connectionManager.snapshotConnections();
        if (snapshot.isEmpty()) {
            return;
        }
        log.info("event=gateway_drain_goaway_broadcast activeConnections={} deadlineInMs={}",
                snapshot.size(), deadlineMs);
        int sent = 0;
        for (UserConnection conn : snapshot) {
            if (conn == null || !conn.isActive()) {
                continue;
            }
            ServerEnvelope goaway = ServerEnvelope.serverGoaway(
                    "goaway-" + UUID.randomUUID().toString().substring(0, 8),
                    GoawayReasonEnum.NODE_DRAINING.getCode(),
                    delayMinMs,
                    delayMaxMs,
                    deadlineMs,
                    List.of());
            connectionManager.sendMessageToConnection(conn, goaway);
            sent++;
            if (sent % DEFAULT_BATCH_SIZE == 0) {
                try {
                    Thread.sleep(TICK_MS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    @Override
    public void onStop() {
        List<UserConnection> remaining = connectionManager.snapshotConnections();
        if (remaining.isEmpty()) {
            return;
        }
        log.info("event=gateway_stop_closing_connections remainingConnections={}", remaining.size());
        for (UserConnection conn : remaining) {
            if (conn != null) {
                connectionManager.closeConnectionSilently(conn, "网关停机关闭残余连接");
            }
        }
    }
}
