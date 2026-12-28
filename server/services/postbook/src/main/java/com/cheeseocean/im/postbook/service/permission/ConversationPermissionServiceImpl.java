package com.cheeseocean.im.postbook.service.permission;

import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.permission.ConversationPermissionRequest;
import com.cheeseocean.im.common.api.permission.ConversationPermissionService;
import com.cheeseocean.im.common.api.permission.PermissionCheckResult;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import org.apache.dubbo.config.annotation.DubboService;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 会话访问权限的唯一领域实现。
 *
 * <p>会话视图是用户设置，不是授权凭证。单聊和个人通知按规范 ID 判定归属，群及群通知读取当前成员事实；
 * 不缓存正授权，保证退出群及仓储故障不会复用旧放行结果。当前契约只判定访问关系，不定义入群历史窗口。</p>
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class ConversationPermissionServiceImpl implements ConversationPermissionService {

    private static final Logger log = CommonLoggers.POSTBOOK;

    private final GroupMemberRepository groupMemberRepository;
    private final GroupMemberEpochRepository groupMemberEpochRepository;
    private final UserConversationSyncPointRepository syncPointRepository;

    @Autowired
    public ConversationPermissionServiceImpl(
            GroupMemberRepository groupMemberRepository,
            ObjectProvider<GroupMemberEpochRepository> groupMemberEpochRepositoryProvider,
            ObjectProvider<UserConversationSyncPointRepository> syncPointRepositoryProvider) {
        this(
                groupMemberRepository,
                groupMemberEpochRepositoryProvider == null ? null : groupMemberEpochRepositoryProvider.getIfAvailable(),
                syncPointRepositoryProvider == null ? null : syncPointRepositoryProvider.getIfAvailable());
    }

    ConversationPermissionServiceImpl(
            GroupMemberRepository groupMemberRepository,
            GroupMemberEpochRepository groupMemberEpochRepository,
            UserConversationSyncPointRepository syncPointRepository) {
        this.groupMemberRepository = groupMemberRepository;
        this.groupMemberEpochRepository = groupMemberEpochRepository;
        this.syncPointRepository = syncPointRepository;
    }

    @Override
    public PermissionCheckResult check(ConversationPermissionRequest request) {
        if (request == null || blank(request.getUserId()) || blank(request.getConversationId())) {
            return deny(ErrorCode.INVALID_PARAM);
        }
        String userId = request.getUserId();
        String conversationId = request.getConversationId();
        if (conversationId.startsWith("s:")) {
            if (!isOwnedSingle(userId, conversationId)) {
                return deny(ErrorCode.CONVERSATION_ACCESS_DENIED);
            }
            return PermissionCheckResult.allow(readMinSeq(userId, conversationId), null);
        }
        if (conversationId.startsWith("n:")) {
            if (!isOwnedNotification(userId, conversationId)) {
                return deny(ErrorCode.CONVERSATION_ACCESS_DENIED);
            }
            return PermissionCheckResult.allow(readMinSeq(userId, conversationId), null);
        }
        String groupId = extractGroupId(conversationId);
        if (blank(groupId)) {
            return deny(ErrorCode.CONVERSATION_ACCESS_DENIED);
        }
        try {
            if (!groupMemberRepository.existsByGroupAndUser(groupId, userId)) {
                return deny(ErrorCode.CONVERSATION_ACCESS_DENIED);
            }
            List<MemberVersionRange> visibleRanges = null;
            if (groupMemberEpochRepository != null) {
                visibleRanges = loadMemberVersionRanges(userId, groupId);
                if (visibleRanges.isEmpty()) {
                    return deny(ErrorCode.CONVERSATION_ACCESS_DENIED);
                }
            }
            return PermissionCheckResult.allow(readMinSeq(userId, conversationId), visibleRanges);
        } catch (RuntimeException exception) {
            log.warn("event=conversation_permission_query_failed conversationId={}",
                    conversationId, SafeLogSanitizer.sanitizeThrowable(exception));
            return deny(ErrorCode.INTERNAL_ERROR);
        }
    }

    private long readMinSeq(String userId, String conversationId) {
        if (syncPointRepository == null) {
            return 0L;
        }
        long minSeq = Math.max(0L, syncPointRepository.getMinSeq(userId, conversationId));
        long deletedSeq = Math.max(0L, syncPointRepository.getDeletedSeq(userId, conversationId));
        return Math.max(minSeq, deletedSeq);
    }

    private List<MemberVersionRange> loadMemberVersionRanges(String userId, String groupId) {
        List<GroupMemberEpoch> epochs = groupMemberEpochRepository.findForUser(userId, List.of(groupId));
        if (epochs == null || epochs.isEmpty()) {
            return List.of();
        }
        boolean hasOpenEpoch = false;
        List<MemberVersionRange> ranges = new ArrayList<>(epochs.size());
        for (GroupMemberEpoch epoch : epochs) {
            if (epoch == null || epoch.getJoinedVersion() <= 0L
                    || epoch.getLeftVersionExclusive() <= epoch.getJoinedVersion()) {
                continue;
            }
            if (epoch.getLeftVersionExclusive() == Long.MAX_VALUE) {
                hasOpenEpoch = true;
            }
            ranges.add(new MemberVersionRange(epoch.getJoinedVersion(), epoch.getLeftVersionExclusive()));
        }
        return hasOpenEpoch ? ranges : List.of();
    }

    /** 本节点业务读取与 RPC 复用同一权限规则，不能把可写会话视图当作成员关系。 */
    public boolean canAccess(String userId, String conversationId) {
        if (blank(userId) || blank(conversationId)) {
            return false;
        }
        if (conversationId.startsWith("s:")) {
            return isOwnedSingle(userId, conversationId);
        }
        if (conversationId.startsWith("n:")) {
            return isOwnedNotification(userId, conversationId);
        }
        String groupId = extractGroupId(conversationId);
        if (blank(groupId)) {
            return false;
        }
        try {
            if (!groupMemberRepository.existsByGroupAndUser(groupId, userId)) {
                return false;
            }
            return groupMemberEpochRepository == null || !loadMemberVersionRanges(userId, groupId).isEmpty();
        } catch (RuntimeException exception) {
            log.warn("event=conversation_permission_query_failed conversationId={}",
                    conversationId, SafeLogSanitizer.sanitizeThrowable(exception));
            return false;
        }
    }

    /**
     * 批量实时过滤用户有权限访问的会话 ID 集合。
     *
     * <p>对 {@code s:/n:} 执行 O(1) 规范参与者校验，对全部群会话合并为单次 {@code findInGroups}
     * 实时查询；不缓存正授权，群仓储异常时 fail-closed。</p>
     */
    public Set<String> filterAccessible(String userId, Collection<String> conversationIds) {
        if (blank(userId) || conversationIds == null || conversationIds.isEmpty()) {
            return Set.of();
        }
        Set<String> allowed = new LinkedHashSet<>();
        Map<String, List<String>> groupConversations = new LinkedHashMap<>();
        for (String conversationId : conversationIds) {
            if (blank(conversationId)) {
                continue;
            }
            if (conversationId.startsWith("s:")) {
                if (isOwnedSingle(userId, conversationId)) {
                    allowed.add(conversationId);
                }
                continue;
            }
            if (conversationId.startsWith("n:")) {
                if (isOwnedNotification(userId, conversationId)) {
                    allowed.add(conversationId);
                }
                continue;
            }
            String groupId = extractGroupId(conversationId);
            if (!blank(groupId)) {
                groupConversations.computeIfAbsent(groupId, ignored -> new ArrayList<>()).add(conversationId);
            }
        }
        if (groupConversations.isEmpty()) {
            return allowed;
        }
        if (groupConversations.size() == 1) {
            Map.Entry<String, List<String>> single = groupConversations.entrySet().iterator().next();
            try {
                if (groupMemberRepository.existsByGroupAndUser(single.getKey(), userId)) {
                    allowed.addAll(single.getValue());
                }
            } catch (RuntimeException exception) {
                log.warn("event=group_membership_query_failed groupId={}",
                        single.getKey(), SafeLogSanitizer.sanitizeThrowable(exception));
            }
            return allowed;
        }
        List<String> groupIds = new ArrayList<>(groupConversations.keySet());
        try {
            List<GroupMember> memberships = groupMemberRepository.findInGroups(userId, groupIds);
            if (memberships != null) {
                for (GroupMember membership : memberships) {
                    if (membership == null || blank(membership.getGroupId())) {
                        continue;
                    }
                    List<String> matched = groupConversations.get(membership.getGroupId());
                    if (matched != null) {
                        allowed.addAll(matched);
                    }
                }
            }
        } catch (RuntimeException exception) {
            log.warn("event=group_membership_batch_query_failed userId={} groupCount={}",
                    userId, groupIds.size(), SafeLogSanitizer.sanitizeThrowable(exception));
        }
        return allowed;
    }

    private boolean isOwnedSingle(String userId, String conversationId) {
        String peer = ConversationIdUtil.peerUser(conversationId, userId);
        return peer != null && !blank(peer) && conversationId.equals(ConversationIdUtil.single(userId, peer));
    }

    private boolean isOwnedNotification(String userId, String conversationId) {
        return conversationId.equals(ConversationIdUtil.notification(userId));
    }

    private static String extractGroupId(String conversationId) {
        if (conversationId.startsWith("g:")) {
            return conversationId.substring(2);
        }
        if (conversationId.startsWith("ng:")) {
            return conversationId.substring(3);
        }
        return null;
    }

    private PermissionCheckResult deny(ErrorCode errorCode) {
        return PermissionCheckResult.deny(Integer.toString(errorCode.getCode()), errorCode.getDesc());
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
