package com.cheeseocean.im.business.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.rpc.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 已读状态统一实现。
 *
 * <p>Redis 热状态提供单调水位，写后缓冲负责落 Mongo；版本日志与控制事件 outbox 使用按
 * {@code (reader, conversationId, readSeq)} 固定的幂等键，使首次推进后部分失败的相同 ACK 重试
 * 在水位不变时仍可安全补齐缺失事件而不产生重复版本或重复 outbox。在线投递失败保留
 * {@code PENDING}，由控制事件补偿调度器与客户端游标拉取恢复。</p>
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class ReadStateServiceImpl implements ReadStateService {

    private final ConversationService conversationService;
    private final ConversationSequenceRepository conversationSequenceRepository;
    private final UserConversationSyncPointRepository syncPointRepository;
    private final ConversationStateStore conversationStateStore;
    private final ReadSeqPersistenceWriter readSeqPersistenceWriter;
    private final ConversationVersionLogRepository versionLogRepository;
    private final ConversationControlEventRepository controlEventRepository;
    private final ControlEventDeliveredBatchWriter deliveredBatchWriter;
    private final ReadStateAsyncEventWriter readStateAsyncEventWriter;
    private final ObjectMapper objectMapper;

    @DubboReference(check = false, retries = 0)
    private ControlNotificationDispatcher controlNotificationDispatcher;

    @DubboReference(check = false, retries = 0)
    private MessageHistoryQueryService messageHistoryQueryService;

    @Autowired
    public ReadStateServiceImpl(
            ConversationService conversationService,
            ConversationSequenceRepository conversationSequenceRepository,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationStateStore conversationStateStore,
            ReadSeqPersistenceWriter readSeqPersistenceWriter,
            ConversationVersionLogRepository versionLogRepository,
            ConversationControlEventRepository controlEventRepository,
            ObjectProvider<ControlEventDeliveredBatchWriter> deliveredBatchWriterProvider,
            ObjectProvider<ReadStateAsyncEventWriter> readStateAsyncEventWriterProvider,
            ObjectMapper objectMapper) {
        this(conversationService, conversationSequenceRepository, syncPointRepository, conversationStateStore,
                readSeqPersistenceWriter, versionLogRepository, controlEventRepository,
                deliveredBatchWriterProvider == null ? null : deliveredBatchWriterProvider.getIfAvailable(),
                readStateAsyncEventWriterProvider == null ? null : readStateAsyncEventWriterProvider.getIfAvailable(),
                objectMapper, null, null);
    }

    ReadStateServiceImpl(ConversationService conversationService,
            ConversationSequenceRepository conversationSequenceRepository,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationStateStore conversationStateStore,
            ReadSeqPersistenceWriter readSeqPersistenceWriter,
            ConversationVersionLogRepository versionLogRepository,
            ConversationControlEventRepository controlEventRepository,
            ObjectMapper objectMapper,
            ControlNotificationDispatcher controlNotificationDispatcher) {
        this(conversationService, conversationSequenceRepository, syncPointRepository, conversationStateStore,
                readSeqPersistenceWriter, versionLogRepository, controlEventRepository, null, objectMapper,
                controlNotificationDispatcher, null);
    }

    ReadStateServiceImpl(ConversationService conversationService,
            ConversationSequenceRepository conversationSequenceRepository,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationStateStore conversationStateStore,
            ReadSeqPersistenceWriter readSeqPersistenceWriter,
            ConversationVersionLogRepository versionLogRepository,
            ConversationControlEventRepository controlEventRepository,
            ObjectMapper objectMapper,
            ControlNotificationDispatcher controlNotificationDispatcher,
            MessageHistoryQueryService messageHistoryQueryService) {
        this(conversationService, conversationSequenceRepository, syncPointRepository, conversationStateStore,
                readSeqPersistenceWriter, versionLogRepository, controlEventRepository, null, objectMapper,
                controlNotificationDispatcher, messageHistoryQueryService);
    }

    ReadStateServiceImpl(ConversationService conversationService,
            ConversationSequenceRepository conversationSequenceRepository,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationStateStore conversationStateStore,
            ReadSeqPersistenceWriter readSeqPersistenceWriter,
            ConversationVersionLogRepository versionLogRepository,
            ConversationControlEventRepository controlEventRepository,
            ControlEventDeliveredBatchWriter deliveredBatchWriter,
            ObjectMapper objectMapper,
            ControlNotificationDispatcher controlNotificationDispatcher,
            MessageHistoryQueryService messageHistoryQueryService) {
        this(conversationService, conversationSequenceRepository, syncPointRepository, conversationStateStore,
                readSeqPersistenceWriter, versionLogRepository, controlEventRepository, deliveredBatchWriter,
                null, objectMapper, controlNotificationDispatcher, messageHistoryQueryService);
    }

    private ReadStateServiceImpl(ConversationService conversationService,
            ConversationSequenceRepository conversationSequenceRepository,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationStateStore conversationStateStore,
            ReadSeqPersistenceWriter readSeqPersistenceWriter,
            ConversationVersionLogRepository versionLogRepository,
            ConversationControlEventRepository controlEventRepository,
            ControlEventDeliveredBatchWriter deliveredBatchWriter,
            ReadStateAsyncEventWriter readStateAsyncEventWriter,
            ObjectMapper objectMapper,
            ControlNotificationDispatcher controlNotificationDispatcher,
            MessageHistoryQueryService messageHistoryQueryService) {
        this.conversationService = conversationService;
        this.conversationSequenceRepository = conversationSequenceRepository;
        this.syncPointRepository = syncPointRepository;
        this.conversationStateStore = conversationStateStore;
        this.readSeqPersistenceWriter = readSeqPersistenceWriter;
        this.versionLogRepository = versionLogRepository;
        this.controlEventRepository = controlEventRepository;
        this.deliveredBatchWriter = deliveredBatchWriter;
        this.readStateAsyncEventWriter = readStateAsyncEventWriter;
        this.objectMapper = objectMapper;
        this.controlNotificationDispatcher = controlNotificationDispatcher;
        this.messageHistoryQueryService = messageHistoryQueryService;
    }

    ReadStateServiceImpl(ConversationService conversationService,
            ConversationSequenceRepository conversationSequenceRepository,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationStateStore conversationStateStore,
            ReadSeqPersistenceWriter readSeqPersistenceWriter,
            ConversationVersionLogRepository versionLogRepository) {
        this(conversationService, conversationSequenceRepository, syncPointRepository, conversationStateStore,
                readSeqPersistenceWriter, versionLogRepository, null, null, null, null, null);
    }

    @Override
    public ReadSeqUpdate acknowledge(String userId, String conversationId, long requestedReadSeq) {
        if (isBlank(userId) || isBlank(conversationId) || requestedReadSeq <= 0) {
            ImMetrics.readAdvance("invalid");
            return null;
        }
        UserConversation conversation = conversationService.getConversation(userId, conversationId);
        if (conversation == null) {
            ImMetrics.readAdvance("not_found");
            return null;
        }

        long knownReadSeq = resolveReadSeq(userId, conversationId);
        long knownMaxSeq = resolveMaxSeq(userId, conversationId);
        Integer exactUnreadAfterRead = resolveExactUnreadAfterPartialRead(
                conversation, userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq);
        ConversationStateStore.ReadState state = exactUnreadAfterRead == null
                ? conversationStateStore.advanceReadState(
                        userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq)
                : conversationStateStore.advanceReadState(
                        userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq, exactUnreadAfterRead);
        // 重复 ACK 同样补写 Mongo，避免首次推进后进程在持久化入队前退出造成永久缺口；仅追平时清零会话未读快照。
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

        String readEventId = buildReadEventId(userId, conversationId, state.readSeq());
        List<String> targets = notificationTargets(conversation, userId);
        if (readStateAsyncEventWriter != null) {
            readStateAsyncEventWriter.enqueue(userId, conversationId, state.readSeq(), readEventId, targets);
        } else {
            versionLogRepository.appendIdempotent(
                    userId, conversationId, ConversationVersionOperation.READ_STATE_UPDATED, readEventId);
            dispatchReadNotification(userId, conversationId, state.readSeq(), readEventId, targets);
        }

        if (!state.changed()) {
            ImMetrics.readAdvance("unchanged");
            return result(userId, conversationId, state.readSeq(), false, List.of());
        }
        ImMetrics.readAdvance("advanced");
        return result(userId, conversationId, state.readSeq(), true, targets);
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

    private long resolveMaxSeq(String userId, String conversationId) {
        return ConversationSeqResolver.resolveUserMaxSeq(
                conversationStateStore, syncPointRepository, conversationSequenceRepository, userId, conversationId);
    }

    private long resolveReadSeq(String userId, String conversationId) {
        return ConversationSeqResolver.resolveReadSeq(
                conversationStateStore, syncPointRepository, userId, conversationId);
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

    private void dispatchReadNotification(
            String readerUserId,
            String conversationId,
            long readSeq,
            String readEventId,
            List<String> targetUserIds) {
        long now = System.currentTimeMillis();
        Map<String, Object> body = Map.of(
                "conversationId", conversationId,
                "readerId", readerUserId,
                "readSeq", readSeq,
                "updatedAt", now);
        // 在线已读控制事件仅保留 7 天用于短时在线补偿；长离线设备重连通过 read-snapshots / version-log 补齐。
        ConversationControlEventPublisher.publish(
                controlEventRepository,
                objectMapper,
                controlNotificationDispatcher,
                conversationId,
                readEventId,
                ControlEventTypeEnum.READ_ADVANCED,
                CommandType.CHAT_READ,
                targetUserIds,
                body,
                now + 7L * 24 * 60 * 60 * 1000,
                true,
                deliveredBatchWriter != null ? deliveredBatchWriter::enqueue : null);
    }

    static String buildReadEventId(String readerUserId, String conversationId, long readSeq) {
        return "read:" + readerUserId + ":" + conversationId + ":" + readSeq;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
