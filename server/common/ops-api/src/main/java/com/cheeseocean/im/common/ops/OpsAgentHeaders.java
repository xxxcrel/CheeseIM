package com.cheeseocean.im.common.ops;

/**
 * {@code ops-center} 与 {@code ops-agent} 之间通信的公共请求头常量。
 *
 * @author xxxcrel
 */
public final class OpsAgentHeaders {

    /** 触发运维动作的操作人标识（用于节点侧日志与审计追踪） */
    public static final String OPERATOR = "X-Ops-Operator";

    /** 关联的审计记录 ID */
    public static final String AUDIT_ID = "X-Ops-Audit-Id";

    private OpsAgentHeaders() {
    }
}
