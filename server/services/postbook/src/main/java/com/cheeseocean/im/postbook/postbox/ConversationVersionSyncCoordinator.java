package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceImpl;
import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.dto.conversation.ConversationIncrementalSyncResult;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository.ConversationVersionAnchor;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * 会话元数据增量/全量同步协调器。
 *
 * <p>基于独立 {@link ConversationVersionAnchor} 校验客户端版本窗口、连续前缀、
 * 晚提交宽限期与 {@code idHash}，不满足连续窗口时安全回退全量同步。</p>
 *
 * @author xxxcrel
 */
final class ConversationVersionSyncCoordinator {

    private static final int VERSION_SYNC_LIMIT = 200;
    /** 允许客户端按页连续增量追赶的最大版本跨度，超出时才回退全量同步，避免高频已读诱发全量风暴。 */
    private static final long MAX_PAGINATED_INCREMENTAL_GAP = 2_000L;

    private final UserConversationRepository stateRepository;
    private final ConversationVersionLogRepository versionLogRepository;
    private final ConversationPermissionServiceImpl accessPermissionService;
    private final ConversationViewCache viewCache;
    private final LongSupplier clockMillis;
    private final long lateCommitGraceMillis;

    ConversationVersionSyncCoordinator(
            UserConversationRepository stateRepository,
            ConversationVersionLogRepository versionLogRepository,
            ConversationPermissionServiceImpl accessPermissionService,
            ConversationViewCache viewCache,
            LongSupplier clockMillis,
            long lateCommitGraceMillis) {
        this.stateRepository = stateRepository;
        this.versionLogRepository = versionLogRepository;
        this.accessPermissionService = accessPermissionService;
        this.viewCache = viewCache;
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
        this.lateCommitGraceMillis = Math.max(0L, lateCommitGraceMillis);
    }

    ConversationIncrementalSyncResult syncConversations(
            String ownerUserId,
            String versionId,
            long version,
            long idHash) {
        ConversationIncrementalSyncResult result = new ConversationIncrementalSyncResult();
        if (isBlank(ownerUserId)) {
            result.setFull(true);
            return result;
        }

        ConversationVersionAnchor anchor = resolveAnchor(ownerUserId);
        long currentHash = viewCache.getConversationIdsHash(ownerUserId);
        result.setIdHash(currentHash);
        if (anchor == null) {
            fillFullSync(ownerUserId, result);
            return result;
        }

        result.setVersionId(anchor.versionId());
        long now = clockMillis.getAsLong();

        if (isBlank(versionId)
                || !Objects.equals(anchor.versionId(), versionId)
                || version < 0L
                || version > anchor.version()) {
            result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
            fillFullSync(ownerUserId, result);
            return result;
        }
        if (version == anchor.version()) {
            if (idHash != currentHash) {
                result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
                fillFullSync(ownerUserId, result);
                return result;
            }
            result.setVersion(anchor.version());
            result.setFull(false);
            return result;
        }

        ConversationVersionLog earliest = versionLogRepository.findEarliest(ownerUserId, anchor.versionId()).orElse(null);
        if (earliest == null) {
            if (version == anchor.version() - 1L && isWithinLateCommitGrace(anchor.updatedAtMillis(), now)) {
                result.setVersion(version);
                result.setFull(false);
                return result;
            }
            result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
            fillFullSync(ownerUserId, result);
            return result;
        }
        if (version < earliest.getVersion() - 1L) {
            result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
            fillFullSync(ownerUserId, result);
            return result;
        }

        List<ConversationVersionLog> logs = versionLogRepository.findAfter(
                ownerUserId, anchor.versionId(), version, VERSION_SYNC_LIMIT);
        if (logs.size() >= VERSION_SYNC_LIMIT && anchor.version() - version > MAX_PAGINATED_INCREMENTAL_GAP) {
            result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
            fillFullSync(ownerUserId, result);
            return result;
        }

        List<ConversationVersionLog> contiguous = new ArrayList<>(logs.size());
        long expected = version + 1L;
        ConversationVersionLog gapLog = null;
        for (ConversationVersionLog log : logs) {
            if (log == null || log.getVersion() < expected) {
                continue;
            }
            if (log.getVersion() > expected) {
                gapLog = log;
                break;
            }
            contiguous.add(log);
            expected++;
        }
        long contiguousVersion = expected - 1L;

        if (logs.size() >= VERSION_SYNC_LIMIT && gapLog == null && contiguousVersion > version) {
            fillIncrementalOrFallbackFull(ownerUserId, anchor, now, contiguousVersion, contiguous, result);
            return result;
        }

        if (gapLog != null) {
            if (isWithinLateCommitGrace(gapLog.getCreatedAt(), now)) {
                fillIncrementalOrFallbackFull(ownerUserId, anchor, now, contiguousVersion, contiguous, result);
                return result;
            }
            result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
            fillFullSync(ownerUserId, result);
            return result;
        }

        if (contiguousVersion < anchor.version()) {
            if (isWithinLateCommitGrace(anchor.updatedAtMillis(), now)) {
                fillIncrementalOrFallbackFull(ownerUserId, anchor, now, contiguousVersion, contiguous, result);
                return result;
            }
            result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
            fillFullSync(ownerUserId, result);
            return result;
        }

        fillIncrementalOrFallbackFull(ownerUserId, anchor, now, contiguousVersion, contiguous, result);
        return result;
    }

    private void fillIncrementalOrFallbackFull(
            String ownerUserId,
            ConversationVersionAnchor anchor,
            long now,
            long incrementalVersion,
            List<ConversationVersionLog> contiguous,
            ConversationIncrementalSyncResult result) {
        result.setVersion(incrementalVersion);
        fillIncrementalSync(ownerUserId, contiguous, result);
        Set<String> insertedIds = result.getInsert().stream()
                .filter(Objects::nonNull)
                .map(UserConversation::getConversationId)
                .collect(Collectors.toSet());
        if (viewCache.hasReappearedDeletedConversationNotIn(ownerUserId, insertedIds)) {
            result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
            fillFullSync(ownerUserId, result);
        }
    }

    private ConversationVersionAnchor resolveAnchor(String ownerUserId) {
        return versionLogRepository.findAnchor(ownerUserId)
                .orElseGet(() -> versionLogRepository.findLatest(ownerUserId)
                        .map(latest -> new ConversationVersionAnchor(
                                latest.getOwnerUserId(),
                                latest.getVersionId(),
                                latest.getVersion(),
                                latest.getCreatedAt()))
                        .orElse(null));
    }

    /**
     * 计算全量同步可安全返回的锚点水位：尾部存在活跃晚提交空洞时停在空洞前的连续水位，
     * 避免客户端跳过尚未落盘的版本。
     */
    private long resolveFullSyncSafeVersion(String ownerUserId, ConversationVersionAnchor anchor, long now) {
        long anchorVersion = anchor.version();
        if (anchorVersion <= 0L) {
            return 0L;
        }
        ConversationVersionLog earliest = versionLogRepository.findEarliest(ownerUserId, anchor.versionId()).orElse(null);
        if (earliest == null) {
            if (anchorVersion == 1L && isWithinLateCommitGrace(anchor.updatedAtMillis(), now)) {
                return 0L;
            }
            return anchorVersion;
        }
        long scanFrom = Math.max(0L, anchorVersion - VERSION_SYNC_LIMIT);
        List<ConversationVersionLog> tailLogs = versionLogRepository.findAfter(
                ownerUserId, anchor.versionId(), scanFrom, VERSION_SYNC_LIMIT);
        if (tailLogs == null || tailLogs.isEmpty()) {
            return anchorVersion;
        }
        long expected = Math.max(scanFrom + 1L, earliest.getVersion());
        for (ConversationVersionLog log : tailLogs) {
            if (log == null || log.getVersion() < expected) {
                continue;
            }
            if (log.getVersion() > expected) {
                if (isWithinLateCommitGrace(log.getCreatedAt(), now)) {
                    return expected - 1L;
                }
                expected = log.getVersion() + 1L;
                continue;
            }
            expected++;
        }
        long visibleHead = expected - 1L;
        if (visibleHead < anchorVersion && isWithinLateCommitGrace(anchor.updatedAtMillis(), now)) {
            return visibleHead;
        }
        return anchorVersion;
    }

    private boolean isWithinLateCommitGrace(long timestampMillis, long nowMillis) {
        return lateCommitGraceMillis > 0L
                && timestampMillis > 0L
                && nowMillis - timestampMillis < lateCommitGraceMillis;
    }

    private void fillFullSync(String ownerUserId, ConversationIncrementalSyncResult result) {
        result.setFull(true);
        List<UserConversation> conversations = stateRepository.findAll(ownerUserId);
        if (conversations == null || conversations.isEmpty()) {
            result.setInsert(new ArrayList<>());
        } else {
            List<String> allIds = conversations.stream()
                    .filter(Objects::nonNull)
                    .map(UserConversation::getConversationId)
                    .toList();
            Set<String> allowed = new HashSet<>(viewCache.visibleIds(ownerUserId, allIds));
            result.setInsert(conversations.stream()
                    .filter(conversation -> conversation != null && allowed.contains(conversation.getConversationId()))
                    .map(conversation -> viewCache.authorizedCopy(
                            ownerUserId, conversation.getConversationId(), conversation))
                    .collect(Collectors.toCollection(ArrayList::new)));
        }
        result.setUpdate(new ArrayList<>());
        result.setDelete(new ArrayList<>());
    }

    private void fillIncrementalSync(
            String ownerUserId,
            List<ConversationVersionLog> logs,
            ConversationIncrementalSyncResult result) {
        result.setFull(false);
        if (logs == null || logs.isEmpty()) {
            return;
        }
        Map<String, ConversationVersionOperation> lastOperationByConversation = new LinkedHashMap<>();
        Set<String> readStateChangedConversationIds = new LinkedHashSet<>();
        for (ConversationVersionLog log : logs) {
            if (log != null && !isBlank(log.getConversationId()) && log.getOperation() != null) {
                if (log.getOperation() == ConversationVersionOperation.READ_STATE_UPDATED) {
                    readStateChangedConversationIds.add(log.getConversationId());
                    continue;
                }
                lastOperationByConversation.put(log.getConversationId(), log.getOperation());
            }
        }
        List<String> allLogIds = new ArrayList<>(lastOperationByConversation.keySet());
        Map<String, UserConversation> current = stateRepository.findByIds(ownerUserId, allLogIds).stream()
                .collect(Collectors.toMap(
                        UserConversation::getConversationId,
                        conversation -> conversation,
                        (left, right) -> left,
                        LinkedHashMap::new));
        // 合并 readStateChanged 与全部变更（含 DELETE）会话集合为单次实时权限与 deleted_seq 逻辑隐藏校验。
        Set<String> allCheckIds = new LinkedHashSet<>(readStateChangedConversationIds);
        allCheckIds.addAll(current.keySet());
        Set<String> allowedAll = new HashSet<>(viewCache.visibleIds(ownerUserId, new ArrayList<>(allCheckIds)));
        List<String> visibleReadChanged = new ArrayList<>();
        for (String id : readStateChangedConversationIds) {
            if (allowedAll.contains(id)) {
                visibleReadChanged.add(id);
            }
        }
        result.setReadStateChangedConversationIds(visibleReadChanged);
        for (Map.Entry<String, ConversationVersionOperation> entry : lastOperationByConversation.entrySet()) {
            String conversationId = entry.getKey();
            ConversationVersionOperation operation = entry.getValue();
            UserConversation conversation = current.get(conversationId);
            if (operation == ConversationVersionOperation.DELETE) {
                if (conversation != null && allowedAll.contains(conversationId)) {
                    result.getInsert().add(viewCache.authorizedCopy(ownerUserId, conversationId, conversation));
                } else {
                    result.getDelete().add(conversationId);
                }
                continue;
            }
            if (conversation == null || !allowedAll.contains(conversationId)) {
                result.getDelete().add(conversationId);
                continue;
            }
            conversation = viewCache.authorizedCopy(ownerUserId, conversationId, conversation);
            if (operation == ConversationVersionOperation.INSERT) {
                result.getInsert().add(conversation);
            } else {
                result.getUpdate().add(conversation);
            }
        }
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
