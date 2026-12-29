package com.cheeseocean.im.common.core.business.repository;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;

/**
 * 用户会话元数据版本日志仓储。
 *
 * @author xxxcrel
 */
public interface ConversationVersionLogRepository {

    /**
     * 追加一条会话变更日志，并返回分配后的版本信息。
     */
    ConversationVersionLog append(String ownerUserId, String conversationId, ConversationVersionOperation operation);

    /**
     * 批量追加多用户多会话版本日志的条目载体。
     */
    record VersionLogEntry(
            String ownerUserId,
            String conversationId,
            ConversationVersionOperation operation,
            String idempotencyKey) {

        public VersionLogEntry {
            idempotencyKey = (idempotencyKey == null || idempotencyKey.isBlank()) ? null : idempotencyKey;
        }

        public VersionLogEntry(
                String ownerUserId,
                String conversationId,
                ConversationVersionOperation operation) {
            this(ownerUserId, conversationId, operation, null);
        }
    }

    /**
     * 批量追加跨会话多用户变更日志（按确定性 owner 顺序原子分配版本区间，支持同批同一用户连续递增版本）。
     */
    void appendBatch(List<VersionLogEntry> entries);

    /**
     * 为多个用户批量追加同一会话的变更日志（如普通群建会话），统一委托至 {@link #appendBatch(List)}。
     */
    default void appendBatch(
            List<String> ownerUserIds,
            String conversationId,
            ConversationVersionOperation operation) {
        if (ownerUserIds == null || ownerUserIds.isEmpty()
                || conversationId == null || conversationId.isBlank()
                || operation == null) {
            return;
        }
        List<VersionLogEntry> entries = new ArrayList<>(ownerUserIds.size());
        for (String ownerUserId : new LinkedHashSet<>(ownerUserIds)) {
            if (ownerUserId != null && !ownerUserId.isBlank()) {
                entries.add(new VersionLogEntry(ownerUserId, conversationId, operation));
            }
        }
        if (!entries.isEmpty()) {
            appendBatch(entries);
        }
    }

    /**
     * 按幂等键追加会话变更日志：已存在同 owner 幂等键时直接返回既有日志，不递增版本号。
     */
    default ConversationVersionLog appendIdempotent(String ownerUserId,
            String conversationId,
            ConversationVersionOperation operation,
            String idempotencyKey) {
        return append(ownerUserId, conversationId, operation);
    }

    /**
     * 查询用户当前版本锚点（优先来自持久 cursor 文档，不随日志 TTL 消失）。
     */
    default Optional<ConversationVersionAnchor> findAnchor(String ownerUserId) {
        return findLatest(ownerUserId).map(log -> new ConversationVersionAnchor(
                log.getOwnerUserId(),
                log.getVersionId(),
                log.getVersion(),
                log.getCreatedAt()));
    }

    /**
     * 查询用户当前最新会话版本。
     */
    Optional<ConversationVersionLog> findLatest(String ownerUserId);

    /** 查询 TTL 保留窗口内最早的一条版本日志。 */
    Optional<ConversationVersionLog> findEarliest(String ownerUserId, String versionId);

    /**
     * 查询指定版本之后的会话变更日志。
     */
    List<ConversationVersionLog> findAfter(String ownerUserId, String versionId, long version, int limit);

    /**
     * 用户会话同步版本锚点快照。
     *
     * @param updatedAtMillis 最近一次分配版本的时间戳；存量未记录时为 0
     */
    record ConversationVersionAnchor(String ownerUserId, String versionId, long version, long updatedAtMillis) {
    }
}
