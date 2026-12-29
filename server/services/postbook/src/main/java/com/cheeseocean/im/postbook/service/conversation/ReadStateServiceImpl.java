package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * 已读状态统一实现。
 *
 * <p>Redis 热状态提供单调水位，写后缓冲负责异步落库；版本日志与控制事件 outbox 使用按
 * {@code (reader, conversationId, readSeq)} 固定的幂等键，使首次推进后部分失败的相同 ACK 重试
 * 在水位不变时仍可安全补齐缺失事件而不产生重复版本或重复 outbox。在线投递失败保留
 * {@code PENDING}，由控制事件补偿调度器与客户端游标拉取恢复。</p>
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class ReadStateServiceImpl implements ReadStateService {

    /** 单聊视图正向短 TTL 本地缓存（仅缓存非空已授权 PRIVATE 视图，null 与异常永不缓存）。 */
    static final long PRIVATE_CONVERSATION_L1_TTL_MS = 5_000L;
    static final int PRIVATE_CONVERSATION_L1_MAX_ENTRIES = 200_000;

    private final ConversationService conversationService;
    private final ConversationStateStore conversationStateStore;
    private final ReadSeqPersistenceWriter readSeqPersistenceWriter;
    private final ReadStateAsyncEventWriter readStateAsyncEventWriter;
    private final ConversationVisibilityResolver visibilityResolver;
    private final LongSupplier clockMillis;
    private final BoundedLocalCache<String, UserConversation> privateConversationCache =
            new BoundedLocalCache<>(PRIVATE_CONVERSATION_L1_MAX_ENTRIES);

    @DubboReference(check = false, retries = 0)
    private MessageHistoryQueryService messageHistoryQueryService;

    @Autowired
    public ReadStateServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            ReadSeqPersistenceWriter readSeqPersistenceWriter,
            ReadStateAsyncEventWriter readStateAsyncEventWriter,
            ConversationVisibilityResolver visibilityResolver) {
        this(conversationService, conversationStateStore, readSeqPersistenceWriter,
                readStateAsyncEventWriter, visibilityResolver, null, System::currentTimeMillis);
    }

    ReadStateServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            ReadSeqPersistenceWriter readSeqPersistenceWriter,
            ReadStateAsyncEventWriter readStateAsyncEventWriter,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService) {
        this(conversationService, conversationStateStore, readSeqPersistenceWriter,
                readStateAsyncEventWriter, visibilityResolver, messageHistoryQueryService, System::currentTimeMillis);
    }

    ReadStateServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            ReadSeqPersistenceWriter readSeqPersistenceWriter,
            ReadStateAsyncEventWriter readStateAsyncEventWriter,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService,
            LongSupplier clockMillis) {
        this.conversationService = conversationService;
        this.conversationStateStore = conversationStateStore;
        this.readSeqPersistenceWriter = readSeqPersistenceWriter;
        this.readStateAsyncEventWriter = readStateAsyncEventWriter;
        this.visibilityResolver = visibilityResolver;
        this.messageHistoryQueryService = messageHistoryQueryService;
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
    }

    @Override
    public ReadSeqUpdate acknowledge(String userId, String conversationId, long requestedReadSeq) {
        if (isBlank(userId) || isBlank(conversationId) || requestedReadSeq <= 0) {
            ImMetrics.readAdvance("invalid");
            return null;
        }
        if (conversationId.startsWith("g:")) {
            return acknowledgeGroup(userId, conversationId, requestedReadSeq);
        }
        if (conversationId.startsWith("s:")) {
            return acknowledgePrivate(userId, conversationId, requestedReadSeq);
        }
        UserConversation conversation = visibilityResolver.resolveAuthorizedConversation(
                conversationService, userId, conversationId);
        if (conversation == null) {
            ImMetrics.readAdvance("not_found");
            return null;
        }
        return acknowledgeWithFallback(userId, conversationId, requestedReadSeq, conversation);
    }

    private ReadSeqUpdate acknowledgeGroup(String userId, String conversationId, long requestedReadSeq) {
        ConversationVisibilityResolver.GroupReadAccess access =
                visibilityResolver.resolveGroupReadAccess(userId, conversationId);
        if (!access.authorized()) {
            ImMetrics.readAdvance("not_found");
            return null;
        }
        List<String> targets = List.of(userId);
        if (!access.superGroup()) {
            ConversationStateStore.HotReadAdvanceResult hot =
                    conversationStateStore.advanceReadWithinHotMax(userId, conversationId, requestedReadSeq, true);
            if (hot != null) {
                return completeAcknowledge(
                        userId, conversationId, requestedReadSeq, hot.state(), hot.knownMaxSeq(), targets);
            }
        }
        ConversationVisibilityResolver.AckWatermark visible =
                visibilityResolver.resolveGroupAckWatermark(
                        userId, conversationId, access, messageHistoryQueryService, true);
        if (!visible.authorized()) {
            ImMetrics.readAdvance("not_found");
            return null;
        }
        long knownReadSeq = visible.knownReadSeq();
        long knownMaxSeq = visible.publishedMaxSeq();
        ConversationStateStore.ReadState state = visible.superGroup()
                ? conversationStateStore.advanceReadSeqOnly(
                        userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq)
                : conversationStateStore.advanceReadState(
                        userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq);
        return completeAcknowledge(userId, conversationId, requestedReadSeq, state, knownMaxSeq, targets);
    }

    private ReadSeqUpdate acknowledgePrivate(String userId, String conversationId, long requestedReadSeq) {
        String peerUserId = ConversationIdUtil.peerUser(conversationId, userId);
        if (isBlank(peerUserId) || !conversationId.equals(ConversationIdUtil.single(userId, peerUserId))) {
            ImMetrics.readAdvance("not_found");
            return null;
        }
        UserConversation conversation = resolveAuthorizedPrivateConversation(userId, conversationId);
        if (conversation == null) {
            ImMetrics.readAdvance("not_found");
            return null;
        }
        ConversationStateStore.HotReadAdvanceResult hot =
                conversationStateStore.advanceReadWithinHotMax(userId, conversationId, requestedReadSeq, false);
        if (hot != null) {
            return completeAcknowledge(
                    userId,
                    conversationId,
                    requestedReadSeq,
                    hot.state(),
                    hot.knownMaxSeq(),
                    notificationTargets(conversation, userId));
        }
        return acknowledgeWithFallback(userId, conversationId, requestedReadSeq, conversation);
    }

    private ReadSeqUpdate acknowledgeWithFallback(
            String userId,
            String conversationId,
            long requestedReadSeq,
            UserConversation conversation) {
        ConversationVisibilityResolver.AckWatermark visible =
                visibilityResolver.resolveAckWatermark(
                        userId, conversationId, messageHistoryQueryService, true);
        if (!visible.authorized()) {
            ImMetrics.readAdvance("not_found");
            return null;
        }
        long knownReadSeq = visible.knownReadSeq();
        long knownMaxSeq = visible.publishedMaxSeq();
        ConversationStateStore.ReadState state;
        if (visible.superGroup()) {
            state = conversationStateStore.advanceReadSeqOnly(
                    userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq);
        } else {
            Integer exactUnreadAfterRead = resolveExactUnreadAfterPartialRead(
                    conversation, userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq);
            state = exactUnreadAfterRead == null
                    ? conversationStateStore.advanceReadState(
                            userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq)
                    : conversationStateStore.advanceReadState(
                            userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq, exactUnreadAfterRead);
        }
        return completeAcknowledge(
                userId,
                conversationId,
                requestedReadSeq,
                state,
                knownMaxSeq,
                notificationTargets(conversation, userId));
    }

    private ReadSeqUpdate completeAcknowledge(
            String userId,
            String conversationId,
            long requestedReadSeq,
            ConversationStateStore.ReadState state,
            long knownMaxSeq,
            List<String> targets) {
        // 重复 ACK 同样补写持久存储，避免首次推进后进程在持久化入队前退出造成永久缺口；仅追平时清零会话未读快照。
        if (state.readSeq() > 0) {
            boolean caughtUp = state.readSeq() >= knownMaxSeq && state.unread() == 0;
            if (caughtUp) {
                readSeqPersistenceWriter.enqueue(userId, conversationId, state.readSeq());
            } else {
                readSeqPersistenceWriter.enqueue(userId, conversationId, state.readSeq(), false);
            }
        }

        // 热状态已推进但上次 version-log / outbox 失败时，相同水位重试（requestedReadSeq >= readSeq）
        // 仍须按确定性幂等键补齐缺失事件；更旧的乱序 ACK 不补发老水位事件。
        boolean shouldCompleteEvents = state.changed()
                || (state.readSeq() > 0 && requestedReadSeq >= state.readSeq());
        if (!shouldCompleteEvents) {
            ImMetrics.readAdvance("unchanged");
            return result(userId, conversationId, state.readSeq(), false, List.of());
        }

        if (readStateAsyncEventWriter != null) {
            String readEventId = ReadStateAsyncEventWriter.buildReadEventId(userId, conversationId, state.readSeq());
            readStateAsyncEventWriter.enqueue(userId, conversationId, state.readSeq(), readEventId, targets);
        }

        if (!state.changed()) {
            ImMetrics.readAdvance("unchanged");
            return result(userId, conversationId, state.readSeq(), false, List.of());
        }
        ImMetrics.readAdvance("advanced");
        return result(userId, conversationId, state.readSeq(), true, targets);
    }

    private UserConversation resolveAuthorizedPrivateConversation(String userId, String conversationId) {
        long now = clockMillis.getAsLong();
        String cacheKey = userId + "|" + conversationId;
        UserConversation cached = privateConversationCache.getIfPresent(cacheKey, now);
        if (cached != null) {
            return cached;
        }
        UserConversation loaded = visibilityResolver.resolveAuthorizedConversation(
                conversationService, userId, conversationId);
        if (loaded == null || loaded.getChatType() != ChatType.PRIVATE.getCode()) {
            return null;
        }
        privateConversationCache.put(cacheKey, loaded, PRIVATE_CONVERSATION_L1_TTL_MS, now);
        return loaded;
    }

    private Integer resolveExactUnreadAfterPartialRead(
            UserConversation conversation,
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownReadSeq,
            long knownMaxSeq) {
        // 活跃群聊成员频繁上报部分已读，跳过同步扫描历史块，交由 maxSeq - readSeq 估算与按需快照回算，防止打穿 postmaster/DB。
        if (conversation != null && conversation.getChatType() == ChatType.GROUP.getCode()) {
            return null;
        }
        long clampedTarget = Math.min(requestedReadSeq, knownMaxSeq);
        if (clampedTarget <= knownReadSeq || clampedTarget >= knownMaxSeq || messageHistoryQueryService == null) {
            return null;
        }
        try {
            long remaining = messageHistoryQueryService.countUnreadMessages(
                    conversationId, userId, clampedTarget, knownMaxSeq);
            return remaining >= 0L ? (int) Math.min(Integer.MAX_VALUE, remaining) : null;
        } catch (RuntimeException ignored) {
            // 历史查询短时不可用不阻塞已读推进；存储层会失效未读缓存，待下次快照按历史精确回算。
            return null;
        }
    }

    private List<String> notificationTargets(UserConversation conversation, String readerUserId) {
        List<String> targets = new ArrayList<>();
        targets.add(readerUserId);
        if (conversation.getChatType() == ChatType.PRIVATE.getCode()
                && !isBlank(conversation.getTargetId())
                && !readerUserId.equals(conversation.getTargetId())) {
            targets.add(conversation.getTargetId());
        }
        return targets;
    }

    private ReadSeqUpdate result(
            String userId, String conversationId, long readSeq, boolean changed,
            List<String> notificationTargets) {
        ReadSeqUpdate result = new ReadSeqUpdate();
        result.setConversationId(conversationId);
        result.setReaderUserId(userId);
        result.setReadSeq(readSeq);
        result.setChanged(changed);
        result.setNotifyUserIds(notificationTargets);
        return result;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
