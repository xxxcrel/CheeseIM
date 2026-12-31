package com.cheeseocean.im.common.core.business.repository;

import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 用户-会话同步位点仓储抽象接口。
 *
 * <p>管理 {@link UserConversationSyncPoint} 的持久化，
 * 存储每位用户在每个会话中的五个正交序列水位（{@code readSeq} / {@code maxSeq} / {@code minSeq} / {@code deletedSeq} / {@code deliveredSeq}）。
 *
 * <p>该仓储是已读回执（read receipt）、消息删除边界和多端同步的核心写路径，
 * 故意与业务属性表分离，
 * 以减小文档体积、降低高频写入带来的并发竞争。
 *
 * @author xxxcrel
 */
public interface UserConversationSyncPointRepository {

    /**
     * 更新用户已读水位线（readSeq）。
     * 由 ReadSeqPersistenceWriter 异步批量调用。
     */
    void updateReadSeq(String userId, String conversationId, long readSeq);

    /**
     * 批量单调推进用户已读水位线（readSeq）。
     *
     * <p>实现必须仅按主键定位并采用单调最大（max）语义，避免过期/乱序写触发唯一键冲突或水位回退。</p>
     */
    default void updateReadSeqBatch(List<ReadSeqUpdate> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        for (ReadSeqUpdate update : updates) {
            if (update != null) {
                updateReadSeq(update.userId(), update.conversationId(), update.readSeq());
            }
        }
    }

    record ReadSeqUpdate(String userId, String conversationId, long readSeq) {
    }

    /** 批量更新会话级送达高水位入参项。 */
    record DeliveredSeqUpdate(String userId, String conversationId, long deliveredSeq) {
    }

    /** 查询用户在指定会话中的已确认送达高水位，无记录时返回 0L。 */
    long getDeliveredSeq(String userId, String conversationId);

    /**
     * 批量单调推进会话级送达高水位（deliveredSeq）。
     *
     * <p>实现必须仅按主键定位并采用单调最大（max）语义，不得覆盖其余水位字段。</p>
     */
    void updateDeliveredSeqBatch(List<DeliveredSeqUpdate> updates);

    /**
     * 批量查询指定 {@code (ownerUserId, conversationId)} 的送达高水位映射，key 为 conversationId（无记录可省略）。
     */
    Map<String, Long> getDeliveredSeqMap(Collection<UserConversationRepository.ConversationKey> keys);

    /** 查询用户在指定会话中的已同步最大序列号。 */
    long getMaxSeq(String userId, String conversationId);

    /**
     * 更新服务端最大序列号（maxSeq）。
     * 由消息投递链路在新消息分配 seq 后调用，确保客户端知道最新上界。
     */
    void updateMaxSeq(String userId, String conversationId, long maxSeq);

    /**
     * 批量单调推进服务端最大序列号。
     *
     * <p>实现必须使用 max 语义承受多副本乱序；默认实现仅用于未实现原生批写的适配器兼容。</p>
     */
    default void updateMaxSeqBatch(List<MaxSeqUpdate> updates) {
        if (updates == null) {
            return;
        }
        for (MaxSeqUpdate update : updates) {
            if (update != null) {
                updateMaxSeq(update.userId(), update.conversationId(), update.maxSeq());
            }
        }
    }

    record MaxSeqUpdate(String userId, String conversationId, long maxSeq) {
    }

    /** 查询用户在指定会话中的最小可见序列号。 */
    long getMinSeq(String userId, String conversationId);

    /**
     * 更新历史消息可见下界（minSeq）。
     * 由消息清理任务调用，推进不可见水位线；不得覆盖 {@code deletedSeq}。
     */
    void updateMinSeq(String userId, String conversationId, long minSeq);

    /** 查询用户在指定会话中主动删除会话时的消息边界（deletedSeq），未删除或无记录时返回 -1L。 */
    long getDeletedSeq(String userId, String conversationId);

    /**
     * 单调推进用户主动删除会话的消息边界（deletedSeq）。
     *
     * <p>实现必须使用单调最大语义（{@code GREATEST} / {@code $max}），确保重试不回退，
     * 且不得修改 {@code maxSeq} / {@code readSeq} / {@code minSeq}。</p>
     */
    void updateDeletedSeq(String userId, String conversationId, long deletedSeq);

    /** 查询用户在指定会话中的已读序列号。 */
    long getReadSeq(String userId, String conversationId);

    /**
     * 查询用户在指定会话集合中的已读序列号映射。
     * 缺失的会话以 0L 填充。
     */
    Map<String, Long> getReadSeqMap(String userId, List<String> conversationIds);

    /**
     * 查询单条偏移量记录，不存在时返回 empty。
     */
    Optional<UserConversationSyncPoint> find(String userId, String conversationId);

    /**
     * 批量查询用户在指定会话中的偏移量记录。
     * 不存在的会话直接跳过。
     */
    List<UserConversationSyncPoint> findByIds(String userId, List<String> conversationIds);

    /**
     * 批量查询多个不同 {@code (userId, conversationId)} 的同步位点记录，缺失键直接跳过。
     */
    default List<UserConversationSyncPoint> findByKeys(
            Collection<UserConversationRepository.ConversationKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        Map<String, Set<String>> grouped = new LinkedHashMap<>();
        for (UserConversationRepository.ConversationKey key : keys) {
            if (key == null
                    || key.ownerUserId() == null || key.ownerUserId().isBlank()
                    || key.conversationId() == null || key.conversationId().isBlank()) {
                continue;
            }
            grouped.computeIfAbsent(key.ownerUserId(), ignored -> new LinkedHashSet<>())
                    .add(key.conversationId());
        }
        if (grouped.isEmpty()) {
            return List.of();
        }
        List<UserConversationSyncPoint> results = new ArrayList<>(keys.size());
        for (Map.Entry<String, Set<String>> entry : grouped.entrySet()) {
            results.addAll(findByIds(entry.getKey(), new ArrayList<>(entry.getValue())));
        }
        return results;
    }

    /**
     * 查询用户在所有会话中的偏移量列表。
     * 客户端全量同步时使用。
     */
    List<UserConversationSyncPoint> findByUserId(String userId);
}
