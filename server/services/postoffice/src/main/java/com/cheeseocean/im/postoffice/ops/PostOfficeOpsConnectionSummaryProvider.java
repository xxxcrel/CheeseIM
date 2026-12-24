package com.cheeseocean.im.postoffice.ops;

import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.common.core.ops.OpsConnectionSummaryProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 基于本节点 {@link ConnectionManager} 内存状态聚合在线连接与平台分布，零远端 Redis 扫描。
 *
 * @author xxxcrel
 */
@Component
@RequiredArgsConstructor
public class PostOfficeOpsConnectionSummaryProvider implements OpsConnectionSummaryProvider {

    private final ConnectionManager connectionManager;

    @Override
    public ConnectionSummarySnapshot capture() {
        List<UserConnection> connections = connectionManager.snapshotConnections();
        Map<String, Long> byPlatform = new LinkedHashMap<>();
        Map<String, Long> byTransport = new LinkedHashMap<>();
        for (UserConnection conn : connections) {
            if (conn == null || !conn.isActive()) {
                continue;
            }
            String platform = conn.getPlatformName();
            String platformKey = (platform == null || platform.isBlank()) ? "unknown" : platform.trim();
            byPlatform.merge(platformKey, 1L, Long::sum);

            String protocol = conn.getProtocol();
            String transportKey = (protocol == null || protocol.isBlank())
                    ? "unknown"
                    : protocol.trim().toLowerCase(Locale.ROOT);
            byTransport.merge(transportKey, 1L, Long::sum);
        }
        return new ConnectionSummarySnapshot(
                connectionManager.getTotalConnectionCount(),
                connectionManager.getOnlineUserCount(),
                byPlatform,
                byTransport);
    }
}
