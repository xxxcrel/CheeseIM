package com.cheeseocean.im.common.core.constants;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * 服务端共享 Redis Key 命名契约。
 */
public final class RedisKeys {

    private static final String AUTH_PREFIX = "cheese_im";

    public static final String USER_RECEIVE_OPTIONS_PREFIX = "user:receive_options:";
    public static final String USER_INFO_PREFIX = "user:info:";

    private RedisKeys() {
    }

    public static String wsTicket(String ticket) {
        return AUTH_PREFIX + ":ws_ticket:" + ticket;
    }

    public static String userSession(String sessionId) {
        return AUTH_PREFIX + ":user_session:" + sessionId;
    }

    public static String userSessions(String userId) {
        return AUTH_PREFIX + ":user_sessions:" + userId;
    }

    public static String deviceSession(String userId, String deviceId) {
        return AUTH_PREFIX + ":device_session:" + userId + ":" + deviceId;
    }

    /**
     * 同设备单调撤销代际 key；与 {@link #deviceSessions(String, String)} 共享 hash tag 保证 Redis Cluster 单槽原子。
     */
    public static String deviceRevokeGeneration(String userId, String deviceId) {
        return AUTH_PREFIX + ":device:{" + hashTag("device-session", userId, deviceId) + "}:gen";
    }

    /**
     * 同设备活跃会话集合 key；与 {@link #deviceRevokeGeneration(String, String)} 共享 hash tag。
     */
    public static String deviceSessions(String userId, String deviceId) {
        return AUTH_PREFIX + ":device:{" + hashTag("device-session", userId, deviceId) + "}:sessions";
    }

    public static String userSecurity(String userId) {
        return AUTH_PREFIX + ":user_security:" + userId;
    }

    /**
     * 已消费的上游登录断言 jti 摘要。
     *
     * <p>调用方必须传入固定长度摘要，避免外部 jti 直接改变 Redis key 结构。</p>
     */
    public static String loginAssertionReplay(String jtiDigest) {
        return AUTH_PREFIX + ":login_assertion:" + jtiDigest;
    }

    /**
     * Refresh token family 单 HASH 状态。
     *
     * <p>familyId 放入 hash tag，current/used/status/session 的 Lua 迁移始终位于同一槽。</p>
     */
    public static String refreshTokenFamily(String familyId) {
        return AUTH_PREFIX + ":refresh_family:{" + familyId + "}";
    }

    public static String userFriends(String userId) {
        return AUTH_PREFIX + ":user_friends:" + userId;
    }

    public static String userFriendRequests(String userId) {
        return AUTH_PREFIX + ":user_friend_requests:" + userId;
    }

    public static String friendRequest(String fromUserId, String toUserId) {
        return AUTH_PREFIX + ":friend_request:" + fromUserId + ":" + toUserId;
    }

    /**
     * 用户在线路由表缓存 key（Redis HASH，field = {@code route:{deviceId}} / {@code heartbeat:{deviceId}}）。
     */
    public static String onlineUser(String userId) {
        return "online:user:v2:" + userId;
    }

    /**
     * 会话到在线路由的辅助索引（Redis HASH，field = {@code userId:deviceId}）。
     */
    public static String onlineSession(String sessionId) {
        return "online:session:v1:" + sessionId;
    }

    /**
     * 用户全局登录 lease 的活跃连接 ZSET。
     *
     * <p>active 与 meta 共享安全 hash tag，CLAIM/RENEW/RELEASE 可在 Redis Cluster 单槽 Lua 内完成。</p>
     */
    public static String loginLeaseActive(String tenantId, String userId) {
        return "online:lease:v3:{" + hashTag("login-lease", tenantId, userId) + "}:active";
    }

    /** 用户全局登录 lease 的连接元数据 HASH。 */
    public static String loginLeaseMetadata(String tenantId, String userId) {
        return "online:lease:v3:{" + hashTag("login-lease", tenantId, userId) + "}:meta";
    }

    public static String convMaxSeq(String conversationId) {
        return "conv:maxSeq:" + conversationId;
    }

    public static String userReadSeq(String userId, String conversationId) {
        return "uc:read:{" + hashTag("uc", userId, conversationId) + "}";
    }

    public static String userMaxSeq(String userId, String conversationId) {
        return "uc:max:{" + hashTag("uc", userId, conversationId) + "}";
    }

    public static String userUnread(String userId, String conversationId) {
        return "uc:unread:{" + hashTag("uc", userId, conversationId) + "}";
    }

    public static String deviceDeliveredSeq(String userId, String deviceId, String conversationId) {
        return "uc:delivered:" + userId + ":" + deviceId + ":" + conversationId;
    }

    /**
     * postmaster ingress inbox 单消息状态。
     */
    public static String ingressMessageInbox(String serverMsgIdFingerprint) {
        return "idem:ingress-message:" + serverMsgIdFingerprint;
    }

    /**
     * postbox 消息发送 inbox。
     */
    public static String messageSendInbox(String identityFingerprint) {
        return "idem:message-send:" + identityFingerprint;
    }

    public static String deliveryIdem(String serverMsgId, String userId, String connectionId) {
        return "idem:delivery:" + serverMsgId + ":" + userId + ":" + connectionId;
    }

    /**
     * HTTP API 按边缘客户端固定窗口限流计数器。
     */
    public static String apiRateLimit(String clientFingerprint, long windowBucket) {
        return "rate:api:" + clientFingerprint + ":" + windowBucket;
    }

    /**
     * HTTP API 已认证用户的固定窗口限流计数器，避免 CGNAT 同出口 IP 互相误伤。
     */
    public static String apiUserRateLimit(String userId, long windowBucket) {
        return "rate:api:user:" + userId + ":" + windowBucket;
    }

    /** HTTP 写接口幂等占位 key。 */
    public static String apiIdempotency(String userId, String method, String path, String keyFingerprint) {
        return "idem:api:" + userId + ":" + method + ":" + path + ":" + keyFingerprint;
    }

    /**
     * 网关节点直连推流服务地址注册 key（value 为 host:port，带心跳续期 TTL）。
     */
    public static String gatewayPushEndpoint(String nodeId) {
        return "gateway:push:node:" + nodeId;
    }

    /**
     * 按节点投递/踢线队列 key（Redis LIST）。
     */
    public static String deliveryNodeQueue(String nodeId) {
        return "delivery:node:{" + hashTag("node", nodeId) + "}";
    }

    /**
     * 节点控制命令优先队列（如 KICKOFF），与主投递队列共享 hash tag 同槽，
     * 防止海量聊天投递积压阻塞踢线与安全会话撤销。
     */
    public static String deliveryNodeControlQueue(String nodeId) {
        return deliveryNodeQueue(nodeId) + ":control";
    }

    /** 节点队列处理中列表，供 ACK、失败重试和进程重启恢复。 */
    public static String deliveryNodeProcessingQueue(String nodeId) {
        return deliveryNodeQueue(nodeId) + ":processing";
    }

    /** 节点队列死信列表，保存超过重试上限或无法解析的消息。 */
    public static String deliveryNodeDeadLetterQueue(String nodeId) {
        return deliveryNodeQueue(nodeId) + ":dead";
    }

    /**
     * 用户级节点投递 attempt 状态。
     */
    public static String nodeDeliveryPending(int shard, String attemptId) {
        return "delivery:pending:{" + nodeDeliveryPendingTag(shard) + "}:" + attemptId;
    }

    /** 用户级节点投递 attempt 的分片超时索引。 */
    public static String nodeDeliveryPendingDeadlines(int shard) {
        return "delivery:pending:{" + nodeDeliveryPendingTag(shard) + "}:deadlines";
    }

    private static String nodeDeliveryPendingTag(int shard) {
        if (shard < 0 || shard >= 64) {
            throw new IllegalArgumentException("node delivery pending shard must be in [0, 63]");
        }
        return "delivery-pending-" + shard;
    }

    /**
     * 生成不会受未转义花括号影响的 Redis hash tag。
     */
    private static String hashTag(String namespace, String... components) {
        StringBuilder identity = new StringBuilder(namespace);
        for (String component : components) {
            String stable = component == null ? "" : component;
            identity.append('|').append(stable.length()).append(':').append(stable);
        }
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(identity.toString().getBytes(StandardCharsets.UTF_8));
    }
}
