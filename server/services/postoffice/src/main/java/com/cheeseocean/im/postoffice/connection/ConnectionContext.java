package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.PlatformType;
import lombok.Data;

import java.io.Serializable;

/**
 * 网关长连接认证身份与租约运行态上下文。
 *
 * @author xxxcrel
 */
@Data
public class ConnectionContext implements Serializable {

    private String connId;
    private String userId;
    private String tenantId;
    private String sessionId;
    private String deviceId;
    private PlatformType platformCode;
    private String clientVersion;
    private Long tokenVersion;
    private ConnectionState state = ConnectionState.PENDING;
    private Long connectedAt;
    private Long lastHeartbeatAt;
    /** 当前连接绑定 IM Token 的签发时间（毫秒）。 */
    private volatile long tokenIssuedAtMs;
    /** 当前连接绑定 IM Token 的过期时间（毫秒）；0 表示未指定。 */
    private volatile long tokenExpiresAtMs;
    /** 最近一次服务端撤销态检查成功时间；volatile 保障 EventLoop 心跳快速路径跨线程可见。 */
    private volatile long sessionValidatedAt;
    private String remoteIp;

    public boolean isAuthenticated() {
        return ConnectionState.AUTHENTICATED == state;
    }

}
