package com.cheeseocean.im.postman.entity;

import com.cheeseocean.im.common.api.enums.PushAttemptState;

import java.time.Instant;

/**
 * 离线推送单用户尝试快照。
 *
 * <p>承载尝试状态、租约到期时间、重试计数与 ownerToken，用于跨副本并发隔离与租约恢复。</p>
 */
public class PushAttempt {

    private final String           serverMsgId;
    private final String           userId;
    private final Instant          createdAt;
    private       PushAttemptState state;
    private final int              attemptCount;
    private final long             leaseUntilMillis;
    private final String           ownerToken;
    private final String           lastError;

    public PushAttempt(String serverMsgId, String userId) {
        this(serverMsgId, userId, Instant.now(), PushAttemptState.CLAIMED, 1, 0L, "", null);
    }

    public PushAttempt(String serverMsgId, String userId, Instant createdAt, boolean cancelled) {
        this(serverMsgId, userId, createdAt,
                cancelled ? PushAttemptState.CANCELLED : PushAttemptState.CLAIMED,
                1, 0L, "", null);
    }

    public PushAttempt(String serverMsgId,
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
