package com.cheeseocean.im.business.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.rpc.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import org.apache.dubbo.config.annotation.DubboService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import com.fasterxml.jackson.databind.ObjectMapper;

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
    private final ObjectMapper objectMapper;

    @DubboReference(check = false, retries = 0)
    private ControlNotificationDispatcher controlNotificationDispatcher;

    @DubboReference(check = false)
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
            ObjectMapper objectMapper) {
        this(conversationService, conversationSequenceRepository, syncPointRepository, conversationStateStore,
                readSeqPersistenceWriter, versionLogRepository, controlEventRepository, objectMapper, null, null);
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
                readSeqPersistenceWriter, versionLogRepository, controlEventRepository, objectMapper,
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
        this.conversationService = conversationService;
        this.conversationSequenceRepository = conversationSequenceRepository;
        this.syncPointRepository = syncPointRepository;
        this.conversationStateStore = conversationStateStore;
        this.readSeqPersistenceWriter = readSeqPersistenceWriter;
        this.versionLogRepository = versionLogRepository;
        this.controlEventRepository = controlEventRepository;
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
                readSeqPersistenceWriter, versionLogRepository, null, null, null, null);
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
                userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq);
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
        versionLogRepository.appendIdempotent(
                userId, conversationId, ConversationVersionOperation.READ_STATE_UPDATED, readEventId);
        List<String> targets = notificationTargets(conversation, userId);
        dispatchReadNotification(userId, conversationId, state.readSeq(), readEventId, targets);

        if (!state.changed()) {
            ImMetrics.readAdvance("unchanged");
            return result(userId, conversationId, state.readSeq(), false, List.of());
        }
        ImMetrics.readAdvance("advanced");
        return result(userId, conversationId, state.readSeq(), true, targets);
    }

    private Integer resolveExactUnreadAfterPartialRead(
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownReadSeq,
            long knownMaxSeq) {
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
        Long hotUserMaxSeq = conversationStateStore.getUserMaxSeq(userId, conversationId);
        if (hotUserMaxSeq != null && hotUserMaxSeq > 0) {
            return hotUserMaxSeq;
        }
        long persistedUserMaxSeq = syncPointRepository.getMaxSeq(userId, conversationId);
        if (persistedUserMaxSeq > 0) {
            return persistedUserMaxSeq;
        }
        Long hotConversationMaxSeq = conversationStateStore.getConversationMaxSeq(conversationId);
        if (hotConversationMaxSeq != null && hotConversationMaxSeq > 0) {
            return hotConversationMaxSeq;
        }
        return Math.max(0L, conversationSequenceRepository.getMaxSeq(conversationId));
    }

    private long resolveReadSeq(String userId, String conversationId) {
        Long hotReadSeq = conversationStateStore.getUserReadSeq(userId, conversationId);
        return hotReadSeq != null && hotReadSeq > 0
                ? hotReadSeq
                : syncPointRepository.getReadSeq(userId, conversationId);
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
        Map<String, Object> body = Map.of(
                "conversationId", conversationId,
                "readerId", readerUserId,
                "readSeq", readSeq,
                "updatedAt", System.currentTimeMillis());
        List<ConversationControlEvent> events = appendControlEvents(conversationId, readEventId, targetUserIds, body);
        if (controlNotificationDispatcher == null) {
            return;
        }
        if (events.isEmpty()) {
            // 未装配 outbox 仓储的测试路径直接走在线快路径。
            dispatchReadPartition(targetUserIds, readEventId, body);
            return;
        }
        for (ConversationControlEvent event : events) {
            if (event.getDeliveryState() == ControlEventDeliveryStateEnum.DELIVERED) {
                continue;
            }
            boolean allAccepted = dispatchReadPartition(event.getTargetUserIds(), event.getEventId(), body);
            if (allAccepted && controlEventRepository != null) {
                try {
                    controlEventRepository.markDeliveredDirectly(event.getEventId());
                } catch (RuntimeException ignored) {
                    // 标记失败保留 PENDING，由补偿调度器去重收口。
                }
            }
        }
    }

    private boolean dispatchReadPartition(List<String> targetUserIds, String deliveryId, Map<String, Object> body) {
        ServerEnvelope envelope = ServerEnvelope.of(CommandType.CHAT_READ, deliveryId, body);
        boolean allAccepted = true;
        boolean hasTarget = false;
        for (String userId : targetUserIds) {
            if (!isBlank(userId)) {
                hasTarget = true;
                ControlNotificationReq request = new ControlNotificationReq();
                request.setUserId(userId);
                request.setEnvelope(envelope);
                request.setDeliveryId(deliveryId);
                try {
                    allAccepted &= controlNotificationDispatcher.dispatch(request);
                } catch (RuntimeException ignored) {
                    allAccepted = false;
                }
            }
        }
        return hasTarget && allAccepted;
    }

    private List<ConversationControlEvent> appendControlEvents(
            String conversationId,
            String readEventId,
            List<String> targetUserIds,
            Map<String, Object> body) {
        if (controlEventRepository == null || objectMapper == null) {
            return List.of();
        }
        String serializedBody;
        try {
            serializedBody = objectMapper.writeValueAsString(body);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize read control event payload", ex);
        }
        ConversationControlEvent event = new ConversationControlEvent();
        event.setEventId(readEventId);
        event.setConversationId(conversationId);
        event.setType(ControlEventTypeEnum.READ_ADVANCED);
        event.setTargetUserIds(targetUserIds);
        event.setPayload(serializedBody);
        event.setExpiresAt(System.currentTimeMillis() + 180L * 24 * 60 * 60 * 1000);
        // outbox 持久化失败必须上抛，禁止吞错返回假成功，由客户端重试按同一 readEventId 补齐。
        List<ConversationControlEvent> events = controlEventRepository.appendPartitioned(event);
        return events == null ? List.of() : events;
    }

    static String buildReadEventId(String readerUserId, String conversationId, long readSeq) {
        return "read:" + readerUserId + ":" + conversationId + ":" + readSeq;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
