package com.cheeseocean.im.common.core.ops;

/**
 * 运维管理平面与主链路观测共享常量定义，消除散落魔法字符串。
 *
 * @author xxxcrel
 */
public final class OpsConstants {

    private OpsConstants() {
    }

    // --- DrainParticipant 名称 ---
    public static final String DRAIN_POSTOFFICE_CONNECTIONS = "postoffice-connections";
    public static final String DRAIN_POST_COMMIT_CACHE_INVALIDATOR = "post-commit-cache-invalidator";
    public static final String DRAIN_USER_MAX_SEQ_WRITER = "user-max-seq-writer";
    public static final String DRAIN_READ_SEQ_WRITER = "read-seq-writer";
    public static final String DRAIN_DELIVERY_SEQ_WRITER = "delivery-seq-writer";

    // --- 消息集群流转分段耗时 stage 标签 ---
    public static final String STAGE_GATEWAY_INGRESS = "gateway_ingress";
    public static final String STAGE_INGRESS_QUEUE_WAIT = "ingress_queue_wait";
    public static final String STAGE_SEQ_ALLOCATE = "seq_allocate";
    public static final String STAGE_POSTMASTER_ORCHESTRATE = "postmaster_orchestrate";
    public static final String STAGE_DELIVERY_QUEUE_WAIT = "delivery_queue_wait";
    public static final String STAGE_ROUTE_AND_DIRECT_PUSH = "route_and_direct_push";
    public static final String STAGE_GATEWAY_SOCKET_WRITE = "gateway_socket_write";
    public static final String STAGE_HISTORY_PERSIST = "history_persist";
    public static final String STAGE_GROUP_FANOUT = "group_fanout";
    public static final String STAGE_OFFLINE_PUSH = "offline_push";
    public static final String STAGE_E2E_ONLINE_APPROX = "e2e_online_approx";

    // --- 网关认证与发送结果低基数标签 ---
    public static final String RESULT_TIMEOUT = "timeout";
    public static final String RESULT_ACCEPTED = "accepted";
    public static final String RESULT_CONTENT_BLOCKED = "content_blocked";
    public static final String RESULT_INVALID_PARAM = "invalid_param";
    public static final String RESULT_PERMISSION_DENIED = "permission_denied";
    public static final String RESULT_MAINTENANCE = "maintenance";
    public static final String RESULT_SERVICE_UNAVAILABLE = "service_unavailable";
    public static final String RESULT_REJECTED = "rejected";
    public static final String RESULT_QUEUE_FAILED = "queue_failed";
    public static final String RESULT_INTERNAL_ERROR = "internal_error";
    public static final String RESULT_SUCCESS = "success";
    public static final String RESULT_BANNED = "banned";
    public static final String RESULT_RATE_LIMITED = "rate_limited";
    public static final String RESULT_DRAINING = "draining";
    public static final String RESULT_FALLBACK = "fallback";
    public static final String TAG_UNKNOWN = "unknown";

    // --- Consul 服务与 KV 路径 ---
    public static final String CONSUL_SERVICE_NAME = "cheeseim-node";
    public static final String CONSUL_KV_RUNTIME_PREFIX = "cheeseim/runtime/";
    public static final String CONSUL_KV_CURRENT_SUFFIX = "/current";
    public static final String CONSUL_KV_FILTER_CURRENT = "cheeseim/filter/current";
    public static final String CONSUL_INDEX_HEADER = "X-Consul-Index";
    public static final String DISCOVERY_SOURCE_STATIC = "static";
    public static final String DISCOVERY_SOURCE_CONSUL = "consul";

    // --- Redis 运维与诊断键 ---
    public static final String REDIS_SEQ_CONV_PREFIX = "im:seq:conv:";
    public static final String REDIS_FILTER_MARKED_STREAM = "ops:filter:marked";

    // --- 实体诊断维度 ---
    public static final String DIAG_KIND_USER = "user";
    public static final String DIAG_KIND_CONVERSATION = "conversation";
    public static final String DIAG_KIND_MESSAGE = "message";

    // --- 队列监听消费组名 ---
    public static final String GROUP_POSTMASTER_INGRESS = "postmaster-ingress";
    public static final String GROUP_POSTMASTER_GROUP_FANOUT = "postmaster-group-fanout";
    public static final String GROUP_PUSH_DELIVERY = "push-delivery";
    public static final String GROUP_PUSH_OFFLINE = "push-offline";
}
