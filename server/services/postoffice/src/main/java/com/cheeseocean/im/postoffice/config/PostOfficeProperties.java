package com.cheeseocean.im.postoffice.config;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;
import lombok.EqualsAndHashCode;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * postoffice 网关传输、连接、线程池与限流配置。
 *
 * @author xxxcrel
 */
@Configuration
@ConfigurationProperties(prefix = "cheeseim.postoffice")
@Data
public class PostOfficeProperties {

    private final TcpConfig tcp = new TcpConfig();
    private final WebSocketConfig websocket = new WebSocketConfig();
    private final ConnectionConfig connection = new ConnectionConfig();
    private final BusinessConfig business = new BusinessConfig();
    private final DeliveryConfig delivery = new DeliveryConfig();
    private final SessionValidationConfig sessionValidation = new SessionValidationConfig();
    private final RouteHeartbeatConfig routeHeartbeat = new RouteHeartbeatConfig();
    private final LoginLeaseConfig loginLease = new LoginLeaseConfig();
    private final MessageLimitsConfig messageLimits = new MessageLimitsConfig();
    private final SendPermissionCacheConfig sendPermissionCache = new SendPermissionCacheConfig();

    /** 网关侧单聊发送权限只读短 TTL L1 缓存配置，削减高频单聊跨进程 Dubbo RPC。 */
    @Data
    public static class SendPermissionCacheConfig {
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.RATE_LIMIT_AND_CACHE,
                description = "网关本地发送权限短缓存开关")
        private volatile boolean enabled = true;

        @Min(0)
        @Max(60_000)
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.RATE_LIMIT_AND_CACHE,
                description = "网关本地发送权限短缓存 TTL（毫秒）")
        private volatile long ttlMs = 5_000L;
        private int maxEntries = 100_000;
    }

    /** 客户端 CHAT_SEND 的 envelope 与各类 content 上限，单位均为字节。 */
    @Data
    public static class MessageLimitsConfig {
        private int maxEnvelopeBodyBytes = 65536;

        @Min(1024)
        @Max(65536)
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.CHAT_AND_MESSAGE,
                description = "单条文本消息最大载荷字节数")
        private volatile int maxTextBytes = 16384;

        @Min(1024)
        @Max(65536)
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.CHAT_AND_MESSAGE,
                description = "单条自定义消息最大载荷字节数")
        private volatile int maxCustomBytes = 65536;

        @Min(1024)
        @Max(65536)
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.CHAT_AND_MESSAGE,
                description = "单条媒体元数据消息最大载荷字节数")
        private volatile int maxMediaMetadataBytes = 32768;
        private int maxDefaultBytes = 32768;
        /** 单连接允许同时在途的异步 CHAT_SEND 上限，防止慢下游时单连接无限积压内存；<=0 表示不限制。 */
        private int maxInflightSendsPerConn = 16;
        /** 单连接允许同时在途的异步状态回执（CHAT_DELIVERY / CHAT_READ）上限；<=0 表示不限制。 */
        private int maxInflightStatusPerConn = 32;
    }

    /** 长连接命令处理线程池配置，独立于 Netty EventLoop。 */
    @Data
    public static class BusinessConfig {
        private int threads = 0;
        private int queueCapacity = 40000;
        /** 送达/已读/输入态等非强序控制命令独立并发池线程数；纯 I/O 等待型 RPC，默认 cores*4 并限定在 [16,128]，避免阻塞同分片 CHAT_SEND。 */
        private int statusThreads = 0;
        /** 非强序控制命令独立并发池队列容量。 */
        private int statusQueueCapacity = 20000;
        /** AUTH 独立并发池线程数，<=0 时按 CPU 核数 * 4（至少 8）自动取值以应对重连风暴。 */
        private int authThreads = 0;
        /** AUTH 独立并发池队列容量，避免风暴期队列过长导致排队超过建连鉴权超时。 */
        private int authQueueCapacity = 8000;
        /** 异步 CHAT_SEND 前置 Redis 抢占与权限校验独立线程池大小，避免阻塞网关分片线程。 */
        private int sendPrepareThreads = 0;
        /** 异步 CHAT_SEND 前置校验线程池队列容量。 */
        private int sendPrepareQueueCapacity = 8_000;
        /** 异步 CHAT_SEND 前置校验任务在队列中的最大允许等待时长（毫秒）；<=0 表示不启用等待超时保护。 */
        private long sendPrepareMaxWaitMs = 1_500L;
        /** 异步 CHAT_SEND 取得 broker ACK 后执行 accepted 落盘与回包的回调线程池大小。 */
        private int sendCompletionThreads = 0;
        /** 异步 CHAT_SEND 回调线程池队列容量。 */
        private int sendCompletionQueueCapacity = 50000;
        /** 是否启用网关侧 CHAT_DELIVERY / CHAT_READ 异步微批聚合。 */
        private boolean statusBatchEnabled = true;
        /** 状态回执单批最大聚合条数。 */
        private int statusBatchSize = 256;
        /** 状态回执聚拢等待窗口（毫秒）。 */
        private long statusBatchLingerMs = 8L;
        /** 单类型状态回执有界聚合队列容量。 */
        private int statusBatchQueueCapacity = 8_000;
        /** 单类型状态回执最大并发在途批量 RPC 数。 */
        private int statusBatchMaxInflight = 16;
        /** 状态回执在聚合队列中的最大允许等待时长（毫秒）；<=0 表示不启用超时保护。 */
        private long statusBatchMaxWaitMs = 1_500L;
        /** 是否启用网关侧单聊发送权限异步微批聚合。 */
        private boolean permissionBatchEnabled = true;
        /** 单聊发送权限单批最大聚合条数。 */
        private int permissionBatchSize = 128;
        /** 单聊发送权限聚拢等待窗口（毫秒）。 */
        private long permissionBatchLingerMs = 4L;
        /** 单聊发送权限有界聚合队列容量。 */
        private int permissionBatchQueueCapacity = 8_000;
        /** 单聊发送权限最大并发在途批量 RPC 数。 */
        private int permissionBatchMaxInflight = 16;
        /** 单聊发送权限在聚合队列中的最大允许等待时长（毫秒）；<=0 表示不启用超时保护。 */
        private long permissionBatchMaxWaitMs = 1_500L;

        public int getActualThreads() {
            return threads <= 0
                    ? Math.max(2, Runtime.getRuntime().availableProcessors() * 2)
                    : threads;
        }

        public int getActualStatusThreads() {
            return statusThreads <= 0
                    ? Math.max(16, Math.min(128, Runtime.getRuntime().availableProcessors() * 4))
                    : statusThreads;
        }

        public int getActualAuthThreads() {
            return authThreads <= 0
                    ? Math.max(8, Runtime.getRuntime().availableProcessors() * 4)
                    : authThreads;
        }

        public int getActualSendPrepareThreads() {
            return sendPrepareThreads <= 0
                    ? Math.max(8, Runtime.getRuntime().availableProcessors() * 4)
                    : sendPrepareThreads;
        }

        public int getActualSendCompletionThreads() {
            return sendCompletionThreads <= 0
                    ? Math.max(4, Runtime.getRuntime().availableProcessors() * 2)
                    : sendCompletionThreads;
        }
    }

    /** 在线投递等待 ChannelFuture 的超时配置。 */
    @Data
    public static class DeliveryConfig {
        private long writeTimeoutMs = 100L;
    }

    /**
     * 已认证长连接的服务端 session 周期复核。
     *
     * <p>主动撤销仍通过 kickoff 立即关闭；本地租约用于吸收高频心跳并兜底丢失的撤销通知。</p>
     */
    @Data
    public static class SessionValidationConfig {
        private long intervalMs = 60_000L;
    }

    /** 在线路由心跳合并与批刷参数。 */
    @Data
    public static class RouteHeartbeatConfig {
        private long persistIntervalMs = 60_000L;
        private int flushBatchSize = 20_000;
    }

    /**
     * 跨节点登录 lease。滚动升级必须先全量部署消费者，再显式开启 enforce。
     */
    @Data
    public static class LoginLeaseConfig {
        private boolean enforce;
        private long ttlMs = 180_000L;
        private long keyGraceMs = 60_000L;
        private long renewIntervalMs = 60_000L;
        private int renewBatchSize = 20_000;
    }

    @Data
    public static class ConnectionConfig {
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.CONNECTION_AND_AUTH,
                description = "用户多端登录冲突与互踢下线策略",
                confirmRequired = true,
                allowedValues = {"DEFAULT_NOT_KICK", "PC_AND_OTHER", "SAME_TERMINAL_KICK", "SAME_CLASS_KICK"})
        private volatile String multiLoginStrategy = "SAME_TERMINAL_KICK";

        @Min(30_000)
        @Max(900_000)
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.CONNECTION_AND_AUTH,
                description = "客户端长连接心跳空闲超时下线毫秒数")
        private volatile long timeoutMs = 300_000L;

        /** 单 postoffice 节点的 TCP + WS 总连接上限，包含未认证连接。 */
        @Min(1_000)
        @Max(500_000)
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.CONNECTION_AND_AUTH,
                description = "单网关节点最大承载连接软上限")
        private volatile int maxConnections = 100_000;

        /** 单节点内单用户已认证连接上限；跨节点一致性由 {@link LoginLeaseConfig} 全局登录租约负责。 */
        @Min(1)
        @Max(50)
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.CONNECTION_AND_AUTH,
                description = "单用户允许同时在线的最大设备连接数",
                confirmRequired = true)
        private volatile int maxConnectionsPerUser = 10;

        /** 断连后远端 Redis 路由/租约批清理分片线程数；<=0 时按 min(4, max(2, cores/4)) 自动取值，封顶连接池占用。 */
        private int cleanupThreads = 0;
        /** 断连批清理总队列容量，覆盖单节点十万级瞬断缓冲。 */
        private int cleanupQueueCapacity = 120_000;
        /** 断连微批清理单批上限，对齐单次 Redis 管道批刷 chunk。 */
        @Min(1)
        private int cleanupBatchSize = 500;
        /** 断连微批清理聚拢等待毫秒数，用于将突发断连合并为批量注销；0 表示不额外等待。 */
        @Min(0)
        private long cleanupLingerMs = 15L;

        /** 单网关节点每秒允许进入 IM Token 验签与撤销态校验的 AUTH 令牌速率，<=0 表示不限流。 */
        @Min(0)
        @Max(50_000)
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.RATE_LIMIT_AND_CACHE,
                description = "单网关节点每秒 AUTH 准入令牌速率（0 表示不限流）")
        private volatile int authRateLimitPerSecond = 0;
        /** AUTH 限流令牌桶突发容量；<=0 时取 max(100, authRateLimitPerSecond)。 */
        private int authRateLimitBurst = 0;

        public int getActualCleanupThreads() {
            return cleanupThreads <= 0
                    ? Math.min(4, Math.max(2, Runtime.getRuntime().availableProcessors() / 4))
                    : cleanupThreads;
        }

        public int getActualAuthRateLimitBurst() {
            if (authRateLimitPerSecond <= 0) {
                return 0;
            }
            return authRateLimitBurst <= 0
                    ? Math.max(100, authRateLimitPerSecond)
                    : authRateLimitBurst;
        }
    }

    @Data
    @EqualsAndHashCode(callSuper = true)
    public static class TcpConfig extends BaseTransportConfig {
        private boolean enabled = true;
    }

    @Data
    @EqualsAndHashCode(callSuper = true)
    public static class WebSocketConfig extends BaseTransportConfig {
        private boolean enabled = true;
        private String path = "/ws";
        /**
         * 是否启用 permessage-deflate 压缩；默认关闭。
         * 开启后每连接需常驻 64-256KB zlib 堆外压缩上下文，且对 Protobuf 二进制帧压缩收益极低。
         */
        private boolean compressionEnabled = false;
    }

    @Data
    public abstract static class BaseTransportConfig {
        private final SslConfig ssl = new SslConfig();
        private int port;
        private int bossThreads = 1;
        private int workerThreads = 0;
        private int idleTimeout = 300;
        /** 建连后未完成认证的最大宽限时间（秒），<=0 表示不启用。 */
        @Min(3)
        @Max(60)
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.CONNECTION_AND_AUTH,
                description = "物理建连后未完成 AUTH 帧握手的自动断连秒数")
        private volatile int authTimeoutSeconds = 15;
        /** <=0 时不强制设置 SO_RCVBUF，交由 OS TCP 自动调优以降低每连接内核缓冲区内存占用。 */
        private int receiveBufferSize = 0;
        /** <=0 时不强制设置 SO_SNDBUF，交由 OS TCP 自动调优。 */
        private int sendBufferSize = 0;
        private boolean tcpNoDelay = true;
        private boolean keepAlive = true;
        private int backlog = 16_384;
        private int maxFrameLength = 65536;
        /** Netty 待发送字节低水位，恢复 writable。 */
        private int writeBufferLowWaterMark = 32 * 1024;
        /** Netty 待发送字节高水位，超过后变为 unwritable。 */
        private int writeBufferHighWaterMark = 64 * 1024;

        public int getActualWorkerThreads() {
            return workerThreads <= 0
                    ? Runtime.getRuntime().availableProcessors() * 2
                    : workerThreads;
        }
    }

    @Data
    public static class SslConfig {
        private boolean enabled;
        private String certPath = "";
        private String keyPath = "";
    }
}
