package com.cheeseocean.im.common.core.store.delivery;

/**
 * 用户设备在会话中的送达高水位热状态。
 *
 * @author xxxcrel
 */
public interface DeliveryStateStore {
    /** changed 表示 ACK 推进了水位，stale 表示授权裁剪后的 ACK 低于原水位。 */
    record AdvanceResult(long deliveredSeq, boolean changed, boolean stale) {
    }

    /**
     * 冷态下原子合并当前热水位、同设备持久水位与已授权裁剪的 ACK。
     * 仅恢复持久水位时不计作 ACK 推进。
     */
    AdvanceResult advanceFromPersisted(
            String userId, String deviceId, String conversationId, long boundedSeq, long persistedSeq);

    /**
     * 单 RTT 热态原子裁剪并推进送达高水位：在单槽 HASH {@code uc:s:<userId>:<conversationId>} 内读取
     * 热 {@code m}（用户可见 maxSeq），以 {@code min(requestedSeq, m)} 单调推进 {@code d:<deviceId>}。
     * 若 {@code m} 或 {@code d:<deviceId>} 缺失，返回 {@code null} 由调用方读取持久水位。
     */
    default AdvanceResult advanceWithinHotMax(
            String userId, String deviceId, String conversationId, long requestedSeq) {
        return null;
    }
}
