package com.cheeseocean.im.common.core.store.delivery;

/**
 * 用户在会话中的送达高水位热状态。
 *
 * @author xxxcrel
 */
public interface DeliveryStateStore {
    /** changed 表示 ACK 推进了水位，stale 表示授权裁剪后的 ACK 低于原水位。 */
    record AdvanceResult(long deliveredSeq, boolean changed, boolean stale) {
    }

    /**
     * 冷态下原子合并当前热水位、会话持久水位与已授权裁剪的 ACK。
     * 仅恢复持久水位时不计作 ACK 推进。
     */
    AdvanceResult advanceFromPersisted(
            String userId, String conversationId, long boundedSeq, long persistedSeq);

    /**
     * 单 RTT 热态原子推进送达高水位：仅当单槽 HASH {@code uc:s:<userId>:<conversationId>} 中已存在 {@code d} 时，
     * 以已授权裁剪的 {@code boundedSeq} 单调推进 {@code d}；若 {@code d} 缺失则返回 {@code null}，
     * 由调用方回源持久水位后走 {@link #advanceFromPersisted(String, String, long, long)}。
     */
    default AdvanceResult advanceIfPresent(
            String userId, String conversationId, long boundedSeq) {
        return null;
    }
}
