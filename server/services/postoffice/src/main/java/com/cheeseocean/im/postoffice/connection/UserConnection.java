package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.PlatformType;
import io.netty.channel.Channel;
import lombok.Data;
import lombok.ToString;

import java.io.Serializable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 网关用户长连接实体，统一承载物理通道句柄、认证身份、会话租约状态与流量背压计数。
 *
 * @author xxxcrel
 */
@Data
@ToString(exclude = "channel")
public class UserConnection implements Serializable {

    private static final long serialVersionUID = 1L;
    /** 累计收到的心跳帧次数。 */
    private final AtomicLong heartbeatCount = new AtomicLong(0);
    /** 累计上行发送的聊天消息条数。 */
    private final AtomicLong sendMsgCount = new AtomicLong(0);
    /** 累计网关从该连接接收到的协议帧总数。 */
    private final AtomicLong recvMsgCount = new AtomicLong(0);
    /** 当前在途异步 CHAT_SEND 计数，用于单连接背压限流。 */
    private final AtomicInteger inflightSends = new AtomicInteger(0);
    /** 当前在途异步状态回执（CHAT_DELIVERY / CHAT_READ）计数，用于单连接背压限流。 */
    private final AtomicInteger inflightStatuses = new AtomicInteger(0);
    /** 连接全局唯一标识。 */
    private String connectionId;
    /** 已认证归属用户 ID；未完成认证前为 null。 */
    private String userId;
    /** 终端平台枚举（1:iOS 2:Android 3:Windows 4:OSX 5:Web 6:MiniWeb 7:Linux 8:CLI）。 */
    private PlatformType platformType;
    /** 当前连接绑定的服务端会话 ID（对应 IM Token jti）。 */
    private String sessionId;
    /** 客户端设备唯一标识，用于多端路由与按设备踢线。 */
    private String deviceId;
    /** 所属租户标识。 */
    private String tenantId;
    /** 客户端上报的平台名称字符串（如 ios / android / web）。 */
    private String platform;
    /** 客户端版本号。 */
    private String clientVersion;
    /** 认证时的 Token 版本号，用于校验旧令牌失效。 */
    private Long tokenVersion;
    /** Redis 全局登录 lease 的 fencing generation；未启用 lease 时为 null。 */
    private Long loginLeaseGeneration;
    /** 传输协议类型（TCP / WebSocket）。 */
    private String protocol;
    /** 底层 Netty 物理通道句柄，不参与序列化。 */
    private transient Channel channel;
    /** 物理连接建立时间戳（毫秒）。 */
    private Long connectTime;
    /** 最近一次收发消息或心跳活跃时间戳（毫秒）。 */
    private volatile Long lastActiveTime;
    /** 当前连接绑定 IM Token 的签发时间（毫秒）。 */
    private volatile long tokenIssuedAtMs;
    /** 当前连接绑定 IM Token 的过期时间（毫秒）；0 表示未指定。 */
    private volatile long tokenExpiresAtMs;
    /** 最近一次服务端撤销态检查成功时间；volatile 保障 EventLoop 心跳快速路径跨线程可见。 */
    private volatile long sessionValidatedAt;
    /** 客户端远端 IP 地址。 */
    private String clientIp;
    /** 客户端 User-Agent（WebSocket 握手时采集）。 */
    private String userAgent;
    /** 连接生命周期状态（PENDING / AUTHENTICATED / CLOSING / CLOSED）。 */
    private volatile ConnectionState state = ConnectionState.PENDING;

    public UserConnection() {
        this.connectTime = System.currentTimeMillis();
        this.lastActiveTime = System.currentTimeMillis();
    }

    public UserConnection(String connectionId, String userId, Integer platformType, Channel channel) {
        this();
        this.connectionId = connectionId;
        this.userId = userId;
        this.platformType = PlatformType.fromCode(platformType);
        this.channel = channel;
    }

    public boolean isAuthenticated() {
        return state == ConnectionState.AUTHENTICATED;
    }

    public boolean isClosed() {
        return state == ConnectionState.CLOSED || state == ConnectionState.CLOSING;
    }

    public void updateLastActiveTime() {
        this.lastActiveTime = System.currentTimeMillis();
    }

    /** 标记连接已完成认证并刷新最近活跃时间。 */
    public void markAuthenticated() {
        this.state = ConnectionState.AUTHENTICATED;
        updateLastActiveTime();
    }

    /** 管理器移除连接时关闭本地认证态，防止排队业务继续复用已结束的生命周期。 */
    public void markClosed() {
        this.state = ConnectionState.CLOSED;
    }

    public boolean isActive() {
        return channel != null && channel.isActive();
    }

    public boolean isTimeout(long timeoutMs) {
        return state == ConnectionState.CLOSED || System.currentTimeMillis() - lastActiveTime > timeoutMs;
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

    /**
     * 尝试占用一个单连接在途状态回执名额；当 {@code limit <= 0} 时不限额。
     */
    public boolean tryAcquireInflightStatus(int limit) {
        if (limit <= 0) {
            inflightStatuses.incrementAndGet();
            return true;
        }
        while (true) {
            int current = inflightStatuses.get();
            if (current >= limit) {
                return false;
            }
            if (inflightStatuses.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    public void releaseInflightStatus() {
        inflightStatuses.updateAndGet(current -> Math.max(0, current - 1));
    }

    public int getInflightStatusCount() {
        return inflightStatuses.get();
    }

    public String getPlatformName() {
        return platformType == null ? PlatformType.UNKNOWN.getDisplayName() : platformType.getDisplayName();
    }
}
