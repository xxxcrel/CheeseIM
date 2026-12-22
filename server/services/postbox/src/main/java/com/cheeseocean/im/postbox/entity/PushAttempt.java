package com.cheeseocean.im.postbox.entity;

import com.cheeseocean.im.common.api.enums.PushAttemptState;

import java.time.Instant;

/**
 * 离线推送单用户尝试快照。
 *
 * <p>承载尝试状态、租约到期时间、重试计数与 ownerToken，用于跨副本并发隔离与租约恢复。</p>
 *
 * @author xxxcrel
 */
public class PushAttempt {

    /** 服务端消息唯一标识。 */
    private final String serverMsgId;
    /** 目标接收用户 ID。 */
    private final String userId;
    /** 推送尝试记录创建时间。 */
    private final Instant createdAt;
    /** 当前推送尝试状态。 */
    private PushAttemptState state;
    /** 累计尝试次数（含当前认领）。 */
    private final int attemptCount;
    /** 当前执行租约到期时间戳（毫秒）。 */
    private final long leaseUntilMillis;
    /** 持有当前租约的执行者令牌，用于 CAS 校验。 */
    private final String ownerToken;
    /** 最近一次失败原因摘要。 */
    private final String lastError;

    public PushAttempt(String serverMsgId, String userId) {
        this(serverMsgId, userId, Instant.now(), PushAttemptState.CLAIMED, 1, 0L, "", null);
    }

    public PushAttempt(String serverMsgId, String userId, Instant createdAt, boolean cancelled) {
        this(serverMsgId, userId, createdAt,
                cancelled ? PushAttemptState.CANCELLED : PushAttemptState.CLAIMED,
                1, 0L, "", null);
    }

    public PushAttempt(
            String serverMsgId,
            String userId,
            Instant createdAt,
            PushAttemptState state,
            int attemptCount,
            long leaseUntilMillis,
            String ownerToken,
            String lastError) {
        this.serverMsgId = serverMsgId;
        this.userId = userId;
        this.createdAt = createdAt;
        this.state = state == null ? PushAttemptState.CLAIMED : state;
        this.attemptCount = Math.max(0, attemptCount);
        this.leaseUntilMillis = Math.max(0L, leaseUntilMillis);
        this.ownerToken = ownerToken == null ? "" : ownerToken;
        this.lastError = lastError;
    }

    public String getServerMsgId() {
        return serverMsgId;
    }

    public String getUserId() {
        return userId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public PushAttemptState getState() {
        return state;
    }

    public int getAttemptCount() {
        return attemptCount;
    }

    public long getLeaseUntilMillis() {
        return leaseUntilMillis;
    }

    public String getOwnerToken() {
        return ownerToken;
    }

    public String getLastError() {
        return lastError;
    }

    public boolean isCancelled() {
        return state == PushAttemptState.CANCELLED;
    }

    public void cancel() {
        this.state = PushAttemptState.CANCELLED;
    }
}
