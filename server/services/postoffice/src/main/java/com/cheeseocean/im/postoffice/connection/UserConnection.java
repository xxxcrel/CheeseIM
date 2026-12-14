package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.PlatformType;
import io.netty.channel.Channel;
import lombok.Data;

import java.io.Serializable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 网关用户长连接实体，封装 TCP/WebSocket 连接元数据、认证上下文与运行态计数。
 *
 * @author xxxcrel
 */
@Data
public class UserConnection implements Serializable {

    public static final int STATUS_CONNECTING = 0;
    public static final int STATUS_CONNECTED = 1;
    public static final int STATUS_AUTHENTICATED = 2;
    public static final int STATUS_DISCONNECTED = 3;
    private static final long serialVersionUID = 1L;
    private final AtomicLong heartbeatCount = new AtomicLong(0);
    private final AtomicLong sendMsgCount = new AtomicLong(0);
    private final AtomicLong recvMsgCount = new AtomicLong(0);
    /** 当前在途异步 CHAT_SEND 计数，用于单连接背压限流。 */
    private final AtomicInteger inflightSends = new AtomicInteger(0);
    /** 连接全局唯一标识。 */
    private String connectionID;
    private String userID;
    /** 终端平台枚举（1:iOS 2:Android 3:Windows 4:OSX 5:Web 6:MiniWeb 7:Linux 8:CLI）。 */
    private PlatformType platformType;
    private String sessionId;
    private String deviceId;
    private String tenantId;
    private String platform;
    private Long tokenVersion;
    /** Redis 全局登录 lease 的 fencing generation；未启用 lease 时为 null。 */
    private Long loginLeaseGeneration;
    /** 传输协议类型（TCP / WebSocket）。 */
    private String protocol;
    private transient Channel channel;
    /** 认证凭证标记（IM Token 认证态）。 */
    private String token;
    private Long connectTime;
    private volatile Long lastActiveTime;
    private volatile boolean authenticated;
    private String clientIP;
    private String userAgent;
    /** 连接状态（0:连接中 1:已连接 2:已认证 3:已断开）。 */
    private volatile int status;
    private ConnectionContext context;

    public UserConnection() {
        this.connectTime = System.currentTimeMillis();
        this.lastActiveTime = System.currentTimeMillis();
        this.authenticated = false;
        this.status = STATUS_CONNECTING;
    }

    public UserConnection(String connectionID, String userID, Integer platformType, Channel channel) {
        this();
        this.connectionID = connectionID;
        this.userID = userID;
        this.platformType = PlatformType.fromCode(platformType);
        this.channel = channel;
        this.status = STATUS_CONNECTED;
    }

    public void updateLastActiveTime() {
        this.lastActiveTime = System.currentTimeMillis();
        if (context != null) {
            context.setLastHeartbeatAt(this.lastActiveTime);
        }
    }

    public void setAuthenticated(String token) {
        this.authenticated = true;
        this.token = token;
        this.status = STATUS_AUTHENTICATED;
        if (context != null) {
            context.setState(ConnectionState.AUTHENTICATED);
        }
        updateLastActiveTime();
    }

    /** 管理器移除连接时关闭本地认证态，防止排队业务继续复用已结束的生命周期。 */
    public void markClosed() {
        this.authenticated = false;
        this.status = STATUS_DISCONNECTED;
        if (context != null) {
            context.setState(ConnectionState.CLOSED);
        }
    }

    public boolean isActive() {
        return channel != null && channel.isActive();
    }

    public boolean isTimeout(long timeoutMs) {
        return status == STATUS_DISCONNECTED || System.currentTimeMillis() - lastActiveTime > timeoutMs;
    }

    public void incrementHeartbeat() {
        heartbeatCount.incrementAndGet();
        updateLastActiveTime();
    }

    public void incrementSendMsg() {
        sendMsgCount.incrementAndGet();
        updateLastActiveTime();
    }

    public void incrementRecvMsg() {
        recvMsgCount.incrementAndGet();
        updateLastActiveTime();
    }

    /**
     * 尝试占用一个单连接在途发送名额；当 {@code limit <= 0} 时不限额。
     */
    public boolean tryAcquireInflightSend(int limit) {
        if (limit <= 0) {
            inflightSends.incrementAndGet();
            return true;
        }
        while (true) {
            int current = inflightSends.get();
            if (current >= limit) {
                return false;
            }
            if (inflightSends.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    public void releaseInflightSend() {
        inflightSends.updateAndGet(current -> Math.max(0, current - 1));
    }

    public int getInflightSendCount() {
        return inflightSends.get();
    }

    public String getPlatformName() {
        return platformType == null ? PlatformType.UNKNOWN.getDisplayName() : platformType.getDisplayName();
    }
}
