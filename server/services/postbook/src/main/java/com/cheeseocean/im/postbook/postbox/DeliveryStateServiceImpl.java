package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.conversation.DeliveryStateService;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.conversation.DeliveryAckCommand;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 会话级送达高水位统一实现；只接受客户端显式 ACK，不接入 channel write 结果。
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class DeliveryStateServiceImpl implements DeliveryStateService {

    private final DeliveryStateStore deliveryStateStore;
    private final UserConversationSyncPointRepository syncPointRepository;
    private final DeliverySeqPersistenceWriter persistenceWriter;
    private final DeliveryNotificationBatchDispatcher notificationBatchDispatcher;
    private final ConversationVisibilityResolver visibilityResolver;
    private final LongSupplier clockMillis;

    @DubboReference(check = false, retries = 0)
    private ControlNotificationDispatcher notificationDispatcher;

    @DubboReference(check = false, retries = 0)
    private MessageHistoryQueryService messageHistoryQueryService;

    @Autowired
    public DeliveryStateServiceImpl(
            DeliveryStateStore deliveryStateStore,
            UserConversationSyncPointRepository syncPointRepository,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver) {
        this(deliveryStateStore, syncPointRepository, persistenceWriter,
                notificationBatchDispatcher, visibilityResolver, null, null, System::currentTimeMillis);
    }

    DeliveryStateServiceImpl(
            DeliveryStateStore deliveryStateStore,
            UserConversationSyncPointRepository syncPointRepository,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService) {
        this(deliveryStateStore, syncPointRepository, persistenceWriter,
                notificationBatchDispatcher, visibilityResolver, messageHistoryQueryService, null, System::currentTimeMillis);
    }

    DeliveryStateServiceImpl(
            DeliveryStateStore deliveryStateStore,
            UserConversationSyncPointRepository syncPointRepository,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService,
            ControlNotificationDispatcher notificationDispatcher) {
        this(deliveryStateStore, syncPointRepository, persistenceWriter,
                notificationBatchDispatcher, visibilityResolver, messageHistoryQueryService,
                notificationDispatcher, System::currentTimeMillis);
    }

    DeliveryStateServiceImpl(
            DeliveryStateStore deliveryStateStore,
            UserConversationSyncPointRepository syncPointRepository,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService,
            ControlNotificationDispatcher notificationDispatcher,
            LongSupplier clockMillis) {
        this.deliveryStateStore = deliveryStateStore;
        this.syncPointRepository = syncPointRepository;
        this.persistenceWriter = persistenceWriter;
        this.notificationBatchDispatcher = notificationBatchDispatcher;
        this.visibilityResolver = visibilityResolver;
        this.messageHistoryQueryService = messageHistoryQueryService;
        this.notificationDispatcher = notificationDispatcher;
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
    }

    private record PrivateAckCandidate(
            int index,
            DeliveryAckCommand command,
            String peerUserId) {
    }

    private record BoundedPrivateAck(
            PrivateAckCandidate candidate,
            long boundedSeq) {
    }

    @Override
    public DeliverySeqUpdate acknowledge(
            String userId, String deviceId, String conversationId,
            long maxDeliveredSeq, String opId) {
        if (blank(userId) || blank(deviceId) || blank(conversationId) || blank(opId) || maxDeliveredSeq <= 0) {
            return null;
        }
        if (conversationId.startsWith("s:")) {
            return acknowledgePrivate(userId, deviceId, conversationId, maxDeliveredSeq);
        }
        return null;
    }

    @Override
    public List<DeliverySeqUpdate> acknowledgeBatch(List<DeliveryAckCommand> commands) {
        if (commands == null || commands.isEmpty()) {
            return List.of();
        }
        if (commands.size() == 1) {
            DeliveryAckCommand command = commands.get(0);
            List<DeliverySeqUpdate> single = new ArrayList<>(1);
            single.add(command == null ? null : acknowledge(
                    command.getUserId(),
                    command.getDeviceId(),
                    command.getConversationId(),
                    command.getMaxDeliveredSeq(),
                    command.getOpId()));
            return single;
        }

        int size = commands.size();
        List<DeliverySeqUpdate> results = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            results.add(null);
        }

        List<PrivateAckCandidate> candidates = new ArrayList<>(size);
        LinkedHashSet<String> distinctPrivateConvIds = new LinkedHashSet<>();
        for (int i = 0; i < size; i++) {
            DeliveryAckCommand cmd = commands.get(i);
            if (cmd == null
                    || blank(cmd.getUserId())
                    || blank(cmd.getDeviceId())
                    || blank(cmd.getConversationId())
                    || blank(cmd.getOpId())
                    || cmd.getMaxDeliveredSeq() <= 0) {
                continue;
            }
            String conversationId = cmd.getConversationId();
            if (!conversationId.startsWith("s:")) {
                continue;
            }
            String peerUserId = ConversationIdUtil.peerUser(conversationId, cmd.getUserId());
            if (blank(peerUserId) || !conversationId.equals(ConversationIdUtil.single(cmd.getUserId(), peerUserId))) {
                continue;
            }
            candidates.add(new PrivateAckCandidate(i, cmd, peerUserId));
            distinctPrivateConvIds.add(conversationId);
        }
        if (candidates.isEmpty()) {
            return results;
        }

        Map<String, Long> watermarks = visibilityResolver.resolvePrivateAckWatermarksBatch(
                distinctPrivateConvIds, messageHistoryQueryService);

        List<BoundedPrivateAck> boundedItems = new ArrayList<>(candidates.size());
        List<DeliveryStateStore.DeliveryAdvanceInput> hotInputs = new ArrayList<>(candidates.size());
        for (PrivateAckCandidate candidate : candidates) {
            DeliveryAckCommand cmd = candidate.command();
            long publishedMaxSeq = watermarks.getOrDefault(cmd.getConversationId(), 0L);
            long bounded = Math.min(cmd.getMaxDeliveredSeq(), publishedMaxSeq);
            if (bounded <= 0L) {
                continue;
            }
            boundedItems.add(new BoundedPrivateAck(candidate, bounded));
            hotInputs.add(new DeliveryStateStore.DeliveryAdvanceInput(
                    cmd.getUserId(), cmd.getConversationId(), bounded));
        }
        if (boundedItems.isEmpty()) {
            return results;
        }

        List<DeliveryStateStore.AdvanceResult> hotResults =
                deliveryStateStore.advanceIfPresentBatch(hotInputs);
        DeliveryStateStore.AdvanceResult[] finalStates =
                new DeliveryStateStore.AdvanceResult[boundedItems.size()];
        List<Integer> coldIndices = new ArrayList<>();
        Map<String, LinkedHashSet<String>> coldConvIdsByUser = new LinkedHashMap<>();

        for (int k = 0; k < boundedItems.size(); k++) {
            DeliveryStateStore.AdvanceResult hotState =
                    (hotResults != null && k < hotResults.size()) ? hotResults.get(k) : null;
            if (hotState != null) {
                finalStates[k] = hotState;
            } else {
                coldIndices.add(k);
                DeliveryAckCommand cmd = boundedItems.get(k).candidate().command();
                coldConvIdsByUser.computeIfAbsent(cmd.getUserId(), ignored -> new LinkedHashSet<>())
                        .add(cmd.getConversationId());
            }
        }

        if (!coldIndices.isEmpty()) {
            Map<ConversationVisibilityResolver.UserConversationKey, Long> persistedDelivered =
                    loadPersistedDeliveredSeqs(coldConvIdsByUser);
            List<DeliveryStateStore.DeliveryPersistedAdvanceInput> coldInputs =
                    new ArrayList<>(coldIndices.size());
            for (int idx : coldIndices) {
                BoundedPrivateAck item = boundedItems.get(idx);
                DeliveryAckCommand cmd = item.candidate().command();
                long persisted = persistedDelivered.getOrDefault(
                        new ConversationVisibilityResolver.UserConversationKey(
                                cmd.getUserId(), cmd.getConversationId()),
                        0L);
                coldInputs.add(new DeliveryStateStore.DeliveryPersistedAdvanceInput(
                        cmd.getUserId(), cmd.getConversationId(), item.boundedSeq(), persisted));
            }
            List<DeliveryStateStore.AdvanceResult> coldResults =
                    deliveryStateStore.advanceFromPersistedBatch(coldInputs);
            for (int j = 0; j < coldIndices.size(); j++) {
                int itemIndex = coldIndices.get(j);
                finalStates[itemIndex] =
                        (coldResults != null && j < coldResults.size()) ? coldResults.get(j) : null;
            }
        }

        for (int k = 0; k < boundedItems.size(); k++) {
            BoundedPrivateAck item = boundedItems.get(k);
            PrivateAckCandidate candidate = item.candidate();
            DeliveryAckCommand cmd = candidate.command();
            results.set(candidate.index(), completeAcknowledge(
                    cmd.getUserId(),
                    cmd.getDeviceId(),
                    cmd.getConversationId(),
                    finalStates[k],
                    candidate.peerUserId()));
        }
        return results;
    }

    private Map<ConversationVisibilityResolver.UserConversationKey, Long> loadPersistedDeliveredSeqs(
            Map<String, LinkedHashSet<String>> coldConvIdsByUser) {
        if (syncPointRepository == null || coldConvIdsByUser.isEmpty()) {
            return Map.of();
        }
        Map<ConversationVisibilityResolver.UserConversationKey, Long> persistedByKey = new HashMap<>();
        for (Map.Entry<String, LinkedHashSet<String>> entry : coldConvIdsByUser.entrySet()) {
            String userId = entry.getKey();
            List<String> convIds = new ArrayList<>(entry.getValue());
            List<UserConversationSyncPoint> syncPoints = syncPointRepository.findByIds(userId, convIds);
            if (syncPoints == null || syncPoints.isEmpty()) {
                continue;
            }
            for (UserConversationSyncPoint sp : syncPoints) {
                if (sp != null && !blank(sp.getConversationId())) {
                    persistedByKey.put(
                            new ConversationVisibilityResolver.UserConversationKey(
                                    userId, sp.getConversationId()),
                            Math.max(0L, sp.getDeliveredSeq()));
                }
            }
        }
        return persistedByKey;
    }

    private DeliverySeqUpdate acknowledgePrivate(
            String userId, String deviceId, String conversationId, long maxDeliveredSeq) {
        String peerUserId = ConversationIdUtil.peerUser(conversationId, userId);
        if (blank(peerUserId) || !conversationId.equals(ConversationIdUtil.single(userId, peerUserId))) {
            return null;
        }
        ConversationVisibilityResolver.AckWatermark visible =
                visibilityResolver.resolveAckWatermark(userId, conversationId, messageHistoryQueryService, false);
        if (!visible.authorized()) {
            return null;
        }
        long bounded = Math.min(maxDeliveredSeq, visible.publishedMaxSeq());
        if (bounded <= 0) {
            return null;
        }
        DeliveryStateStore.AdvanceResult state =
                deliveryStateStore.advanceIfPresent(userId, conversationId, bounded);
        if (state == null) {
            long persisted = syncPointRepository.getDeliveredSeq(userId, conversationId);
            state = deliveryStateStore.advanceFromPersisted(userId, conversationId, bounded, persisted);
        }
        return completeAcknowledge(userId, deviceId, conversationId, state, peerUserId);
    }

    private DeliverySeqUpdate completeAcknowledge(
            String userId,
            String deviceId,
            String conversationId,
            DeliveryStateStore.AdvanceResult state,
            String peerUserId) {
        if (state == null || state.deliveredSeq() <= 0) {
            return null;
        }
        DeliverySeqUpdate update = result(userId, deviceId, conversationId, state);
        // 明显过时的乱序旧 ACK 直接短路，避免重复触发持久化和发件人通知放大；同水位重试仍补齐半提交。
        if (state.stale()) {
            return update;
        }
        // 重复 ACK 也补写，修复“Redis 已推进但首次 writer 入队失败”的半提交。
        persistenceWriter.enqueue(userId, conversationId, state.deliveredSeq());
        submitPrivateSenderNotification(peerUserId, update);
        return update;
    }

    private void submitPrivateSenderNotification(String peerUserId, DeliverySeqUpdate update) {
        if (notificationBatchDispatcher == null
                || notificationDispatcher == null
                || blank(peerUserId)
                || peerUserId.equals(update.getRecipientUserId())) {
            return;
        }
        long now = clockMillis.getAsLong();
        notificationBatchDispatcher.enqueue(
                update.getConversationId(),
                update.getRecipientUserId(),
                update.getDeviceId(),
                peerUserId,
                update.getDeliveredSeq(),
                now,
                notificationDispatcher);
    }

    private DeliverySeqUpdate result(
            String userId, String deviceId, String conversationId,
            DeliveryStateStore.AdvanceResult state) {
        DeliverySeqUpdate update = new DeliverySeqUpdate();
        update.setRecipientUserId(userId);
        update.setDeviceId(deviceId);
        update.setConversationId(conversationId);
        update.setDeliveredSeq(state.deliveredSeq());
        update.setChanged(state.changed());
        return update;
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
