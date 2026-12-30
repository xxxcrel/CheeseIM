package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 已读状态统一实现。
 *
 * <p>Redis 热状态提供单调水位，写后缓冲负责异步落库；{@code CHAT_READ} 在线通知经
 * {@link ReadStateAsyncEventWriter} 微批合并后尽力直推，离线多端通过已持久化的 {@code read_seq}
 * 与 {@code /read-snapshots} 主动同步收敛。</p>
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class ReadStateServiceImpl implements ReadStateService {

    private final ConversationService conversationService;
    private final ConversationStateStore conversationStateStore;
    private final ReadSeqPersistenceWriter readSeqPersistenceWriter;
    private final ReadStateAsyncEventWriter readStateAsyncEventWriter;
    private final ConversationVisibilityResolver visibilityResolver;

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
                readStateAsyncEventWriter, visibilityResolver, null);
    }

    ReadStateServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            ReadSeqPersistenceWriter readSeqPersistenceWriter,
            ReadStateAsyncEventWriter readStateAsyncEventWriter,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService) {
        this.conversationService = conversationService;
        this.conversationStateStore = conversationStateStore;
        this.readSeqPersistenceWriter = readSeqPersistenceWriter;
        this.readStateAsyncEventWriter = readStateAsyncEventWriter;
        this.visibilityResolver = visibilityResolver;
        this.messageHistoryQueryService = messageHistoryQueryService;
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
                conversationService, userId, conversationId, messageHistoryQueryService);
        if (conversation == null) {
            ImMetrics.readAdvance("not_found");
            return null;
        }
        return acknowledgeWithFallback(
                userId,
                conversationId,
                requestedReadSeq,
                ChatType.fromCode(conversation.getChatType()),
                notificationTargets(conversation, userId));
    }

    private ReadSeqUpdate acknowledgeGroup(String userId, String conversationId, long requestedReadSeq) {
        ConversationVisibilityResolver.GroupReadAccess access =
                visibilityResolver.resolveGroupReadAccess(userId, conversationId);
        if (!access.authorized()) {
            ImMetrics.readAdvance("not_found");
            return null;
        }
        List<String> targets = List.of(userId);
        ConversationVisibilityResolver.AckWatermark visible =
                visibilityResolver.resolveGroupAckWatermark(
                        userId, conversationId, access, messageHistoryQueryService, false);
        if (!visible.authorized()) {
            ImMetrics.readAdvance("not_found");
            return null;
        }
        long knownMaxSeq = visible.publishedMaxSeq();
        if (knownMaxSeq <= 0L) {
            ImMetrics.readAdvance("unchanged");
            return result(userId, conversationId, 0L, false, List.of());
        }
        ConversationStateStore.ReadState state = advanceReadSeqWithFallback(
                userId, conversationId, requestedReadSeq, knownMaxSeq);
        return completeAcknowledge(userId, conversationId, requestedReadSeq, state, knownMaxSeq, targets);
    }

    private ReadSeqUpdate acknowledgePrivate(String userId, String conversationId, long requestedReadSeq) {
        String peerUserId = ConversationIdUtil.peerUser(conversationId, userId);
        if (isBlank(peerUserId) || !conversationId.equals(ConversationIdUtil.single(userId, peerUserId))) {
            ImMetrics.readAdvance("not_found");
            return null;
        }
        List<String> targets = userId.equals(peerUserId)
                ? List.of(userId)
                : List.of(userId, peerUserId);
        return acknowledgeWithFallback(userId, conversationId, requestedReadSeq, ChatType.PRIVATE, targets);
    }

    private ReadSeqUpdate acknowledgeWithFallback(
            String userId,
            String conversationId,
            long requestedReadSeq,
            ChatType chatType,
            List<String> targets) {
        ConversationVisibilityResolver.AckWatermark visible =
                visibilityResolver.resolveAckWatermark(
                        userId, conversationId, messageHistoryQueryService, false);
        if (!visible.authorized()) {
            ImMetrics.readAdvance("not_found");
            return null;
        }
        long knownMaxSeq = visible.publishedMaxSeq();
        if (knownMaxSeq <= 0L) {
            ImMetrics.readAdvance("unchanged");
            return result(userId, conversationId, 0L, false, List.of());
        }
        ConversationStateStore.ReadState state = advanceReadSeqWithFallback(
                userId, conversationId, requestedReadSeq, knownMaxSeq);
        return completeAcknowledge(userId, conversationId, requestedReadSeq, state, knownMaxSeq, targets);
    }

    private ConversationStateStore.ReadState advanceReadSeqWithFallback(
            String userId, String conversationId, long requestedReadSeq, long knownMaxSeq) {
        ConversationStateStore.ReadState state = conversationStateStore.advanceReadSeqIfPresent(
                userId, conversationId, requestedReadSeq, knownMaxSeq);
        if (state != null) {
            return state;
        }
        long knownReadSeq = visibilityResolver.resolveReadSeq(userId, conversationId);
        return conversationStateStore.advanceReadSeqOnly(
                userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq);
    }

    private ReadSeqUpdate completeAcknowledge(
            String userId,
            String conversationId,
            long requestedReadSeq,
            ConversationStateStore.ReadState state,
            long knownMaxSeq,
            List<String> targets) {
        // 相同水位重试（requestedReadSeq >= readSeq）补发尽力在线通知并补写持久存储；
        // 更旧的乱序 ACK 直接短路，避免重复入队写库与广播老水位通知。
        boolean shouldCompleteEvents = state.changed()
                || (state.readSeq() > 0 && requestedReadSeq >= state.readSeq());
        if (!shouldCompleteEvents) {
            ImMetrics.readAdvance("unchanged");
            return result(userId, conversationId, state.readSeq(), false, List.of());
        }

        // 重复 ACK 同样补写持久存储，避免首次推进后进程在持久化入队前退出造成永久缺口；仅追平时清零会话未读快照。
        if (state.readSeq() > 0) {
            boolean caughtUp = state.readSeq() >= knownMaxSeq && state.unread() == 0;
            if (caughtUp) {
                readSeqPersistenceWriter.enqueue(userId, conversationId, state.readSeq());
            } else {
                readSeqPersistenceWriter.enqueue(userId, conversationId, state.readSeq(), false);
            }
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
