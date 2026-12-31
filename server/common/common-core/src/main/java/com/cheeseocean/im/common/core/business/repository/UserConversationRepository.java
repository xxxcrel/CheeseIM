package com.cheeseocean.im.common.core.business.repository;

import com.cheeseocean.im.common.api.business.domain.UserConversation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用户-会话业务状态仓储抽象接口。
 *
 * <p>管理 {@link UserConversation} 的持久化，
 * 仅涵盖业务配置类字段（置顶、免打扰、草稿等）以及少量兼容性展示字段。
 * 序列号同步字段（readSeq / maxSeq / minSeq / deletedSeq）由偏移量仓储负责。</p>
 *
 * @author xxxcrel
 */
public interface UserConversationRepository {

    /**
     * 原子条件插入单条会话视图：仅在记录原本不存在且本次底层唯一约束确认真正插入时返回 {@code true}；
     * 已存在时忽略且不覆盖用户个性化配置，返回 {@code false}。
     */
    boolean createIfAbsent(UserConversation conversation);

    /**
     * 批量原子条件插入会话视图：已存在时忽略（不覆盖用户个性化配置），仅返回本次原子写入真正新插入的主键集合。
     */
    List<ConversationKey> createIfAbsentBatch(List<UserConversation> conversations);

    /**
     * 批量检查多个不同 {@code (ownerUserId, conversationId)} 视图键的存在性，返回已存在的键集合。
     */
    Set<ConversationKey> findExistingKeys(Collection<ConversationKey> keys);

    /** 批量保存会话业务状态。 */
    void saveAll(List<UserConversation> conversations);

    /**
     * 按字段更新单条会话。
     *
     * @param fields key 为 BSON 字段名，value 为新值
     */
    void updateFields(String ownerUserId, String conversationId, Map<String, Object> fields);

    /**
     * 按字段批量更新同一会话 ID 的多个用户会话记录。
     *
     * @param ownerUserIds 目标用户 ID 列表
     * @param fields       key 为 BSON 字段名，value 为新值
     */
    void updateBatchFields(List<String> ownerUserIds, String conversationId, Map<String, Object> fields);

    /** 用户会话主键定位项。 */
    record ConversationKey(String ownerUserId, String conversationId) {
    }

    /**
     * 批量将多个不同 (ownerUserId, conversationId) 的未读计数归零。
     *
     * <p>用于 {@code ReadSeqPersistenceWriter} 异步刷库，把 N 次单文档更新收敛为 1 次无序 BulkWrite。</p>
     */
    default void resetUnreadCountBatch(List<ConversationKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        Map<String, Object> fields = Map.of("unreadCount", 0);
        for (ConversationKey key : keys) {
            if (key != null) {
                updateFields(key.ownerUserId(), key.conversationId(), fields);
            }
        }
    }

    /**
     * 删除指定用户维度的会话状态。
     *
     * <p>只影响 ownerUserId 自己的会话列表，不删除历史消息，也不影响其他参与者。
     */
    void delete(String ownerUserId, String conversationId);

    /** 查询单条会话业务状态，不存在时返回 null。 */
    UserConversation findOne(String ownerUserId, String conversationId);

    /** 查询用户全部会话，按 updatedAt 倒序 */
    List<UserConversation> findAll(String ownerUserId);

    /** 批量查询指定会话，不存在的跳过 */
    List<UserConversation> findByIds(String ownerUserId, List<String> conversationIds);

    /**
     * 批量查询多个不同 {@code (ownerUserId, conversationId)} 的会话业务状态，不存在的键直接跳过。
     */
    default List<UserConversation> findByKeys(Collection<ConversationKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        Map<String, Set<String>> grouped = new LinkedHashMap<>();
        for (ConversationKey key : keys) {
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
        List<UserConversation> results = new ArrayList<>(keys.size());
        for (Map.Entry<String, Set<String>> entry : grouped.entrySet()) {
            results.addAll(findByIds(entry.getKey(), new ArrayList<>(entry.getValue())));
        }
        return results;
    }

    /** 获取用户所有会话 ID */
    List<String> findConversationIds(String ownerUserId);

    /**
     * 查询指定用户集合中，已经存在该会话记录的用户 ID。
     */
    List<String> findExistingOwnerUserIds(List<String> ownerUserIds, String conversationId);

    /**
     * 查询用户所有设置为 RECEIVE_NOT_NOTIFY 的会话 ID。
     */
    List<String> findNotNotifyConversationIds(String ownerUserId);

    /**
     * 查询用户置顶会话 ID 列表。
     */
    List<String> findPinnedConversationIds(String ownerUserId);
}
