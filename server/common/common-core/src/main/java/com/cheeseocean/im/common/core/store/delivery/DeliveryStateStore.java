package com.cheeseocean.im.common.core.store.delivery;

import java.util.ArrayList;
import java.util.List;

/**
 * 用户在会话中的送达高水位热状态。
 *
 * @author xxxcrel
 */
public interface DeliveryStateStore {

    /** changed 表示 ACK 推进了水位，stale 表示授权裁剪后的 ACK 低于原水位。 */
    record AdvanceResult(long deliveredSeq, boolean changed, boolean stale) {
    }

    /** 批量热态推进输入。 */
    record DeliveryAdvanceInput(String userId, String conversationId, long boundedSeq) {
    }

    /** 批量冷态回源推进输入。 */
    record DeliveryPersistedAdvanceInput(
            String userId,
            String conversationId,
            long boundedSeq,
            long persistedSeq) {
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

    /**
     * 批量热态原子推进送达高水位，按入参位置一一对应返回；
     * 入参为 {@code null} 或对应热键缺失 {@code d} 字段时该位置返回 {@code null}。
     */
    default List<AdvanceResult> advanceIfPresentBatch(List<DeliveryAdvanceInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        List<AdvanceResult> results = new ArrayList<>(inputs.size());
        for (DeliveryAdvanceInput input : inputs) {
            if (input == null) {
                results.add(null);
            } else {
                results.add(advanceIfPresent(input.userId(), input.conversationId(), input.boundedSeq()));
            }
        }
        return results;
    }

    /**
     * 批量冷态原子合并热水位、持久水位与已授权裁剪 ACK，按入参位置一一对应返回；
     * 入参为 {@code null} 时该位置返回 {@code null}。
     */
    default List<AdvanceResult> advanceFromPersistedBatch(List<DeliveryPersistedAdvanceInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        List<AdvanceResult> results = new ArrayList<>(inputs.size());
        for (DeliveryPersistedAdvanceInput input : inputs) {
            if (input == null) {
                results.add(null);
            } else {
                results.add(advanceFromPersisted(
                        input.userId(), input.conversationId(), input.boundedSeq(), input.persistedSeq()));
            }
        }
        return results;
    }
}
