package com.cheeseocean.im.common.core.business.repository;

import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 用户-会话同步位点仓储抽象接口。
 *
 * <p>管理 {@link UserConversationSyncPoint} 的持久化，
 * 存储每位用户在每个会话中的四个正交序列水位（{@code readSeq} / {@code maxSeq} / {@code minSeq} / {@code deletedSeq}）。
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
     * <p>实现必须仅按主键定位并使用 {@code $max} 语义，避免过期/乱序写触发唯一键冲突（E11000）。</p>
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
     * <p>实现必须使用 max 语义承受多副本乱序；默认实现仅用于非 Mongo 适配器兼容。</p>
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

    /** 查询用户在指定会话中主动删除会话时的消息边界（deletedSeq）。 */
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
    List<UserConversationSyncPoint> findByKeys(Collection<UserConversationRepository.ConversationKey> keys);

    /**
     * 在当前事务内按 {@code (userId, conversationId)} 升序锁定并返回同步位点（当前读），
     * 用于将消息驱动补建视图与并发删除会话串行化，避免先检查后插入导致的旧重放复活。
     *
     * <p>关系型存储确保缺失键以零值行占位后执行 {@code ORDER BY user_id ASC, conversation_id ASC FOR UPDATE}。</p>
     */
    List<UserConversationSyncPoint> lockByKeys(Collection<UserConversationRepository.ConversationKey> keys);

    /**
     * 查询指定用户可能缺失会话视图的同步位点候选：
     * 包括持久化已满足 {@code maxSeq > max(deletedSeq, minSeq)} 且视图缺失的会话，
     * 以及 {@code deletedSeq > 0} 且视图缺失的会话（供同步路径复核热 {@code uc:max} 应对异步刷库窗口）。
     */
    List<UserConversationSyncPoint> findMissingViewCandidates(String userId, int limit);

    /**
     * 查询用户在所有会话中的偏移量列表。
     * 客户端全量同步时使用。
     */
    List<UserConversationSyncPoint> findByUserId(String userId);
}
