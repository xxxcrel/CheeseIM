package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.common.core.ops.OpsDiagnosticsProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code postoffice} 只读用户连接诊断提供者（纯内存读取，零 Redis 扫描与零明文泄漏）。
 *
 * @author xxxcrel
 */
@Component
public class PostOfficeDiagnosticsProvider implements OpsDiagnosticsProvider {

    private final ConnectionManager connectionManager;

    public PostOfficeDiagnosticsProvider(ConnectionManager connectionManager) {
        this.connectionManager = connectionManager;
    }

    @Override
    public Map<String, Object> diagnoseUser(String userId) {
        List<UserConnection> connections = connectionManager.getUserConnections(userId);
        List<Map<String, Object>> connViews = new ArrayList<>(connections.size());
        for (UserConnection conn : connections) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("connectionId", conn.getConnectionID());
            item.put("platform", conn.getPlatformName());
            item.put("deviceId", conn.getDeviceId());
            item.put("sessionId", conn.getSessionId());
            item.put("connectedAtMs", conn.getConnectTime());
            item.put("lastActiveAtMs", conn.getLastActiveTime());
            item.put("writable", conn.getChannel() != null && conn.getChannel().isWritable());
            connViews.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("activeConnectionCount", connViews.size());
        out.put("connections", connViews);
        return out;
    }
}
