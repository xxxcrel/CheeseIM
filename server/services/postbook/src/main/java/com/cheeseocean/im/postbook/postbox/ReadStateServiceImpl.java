package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ReadAckCommand;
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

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

    private record PendingBatchRead(
            ReadAckCommand command,
            boolean group,
            ConversationVisibilityResolver.UserConversationKey key,
            List<String> targets) {
    }

    private record AdvanceReadCandidate(
            int index,
            ReadAckCommand command,
            long knownMaxSeq,
            List<String> targets) {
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

    @Override
    public List<ReadSeqUpdate> acknowledgeBatch(List<ReadAckCommand> commands) {
        if (commands == null || commands.isEmpty()) {
            return List.of();
        }
        if (commands.size() == 1) {
            ReadAckCommand command = commands.get(0);
            List<ReadSeqUpdate> single = new ArrayList<>(1);
            if (command == null) {
                ImMetrics.readAdvance("invalid");
                single.add(null);
            } else {
                single.add(acknowledge(
                        command.getUserId(),
                        command.getConversationId(),
                        command.getReadSeq()));
            }
            return single;
        }

        int size = commands.size();
        List<ReadSeqUpdate> results = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            results.add(null);
        }

        PendingBatchRead[] pendingByIndex = new PendingBatchRead[size];
        LinkedHashSet<String> distinctPrivateConvIds = new LinkedHashSet<>();
        LinkedHashSet<ConversationVisibilityResolver.UserConversationKey> distinctGroupKeys =
                new LinkedHashSet<>();

        for (int i = 0; i < size; i++) {
            ReadAckCommand cmd = commands.get(i);
            if (cmd == null
                    || isBlank(cmd.getUserId())
                    || isBlank(cmd.getConversationId())
                    || cmd.getReadSeq() <= 0) {
                ImMetrics.readAdvance("invalid");
                continue;
            }
            String userId = cmd.getUserId();
            String convId = cmd.getConversationId();
            if (convId.startsWith("s:")) {
                String peerUserId = ConversationIdUtil.peerUser(convId, userId);
                if (isBlank(peerUserId) || !convId.equals(ConversationIdUtil.single(userId, peerUserId))) {
                    ImMetrics.readAdvance("not_found");
                    continue;
                }
                List<String> targets = userId.equals(peerUserId)
                        ? List.of(userId)
                        : List.of(userId, peerUserId);
                ConversationVisibilityResolver.UserConversationKey key =
                        new ConversationVisibilityResolver.UserConversationKey(userId, convId);
                pendingByIndex[i] = new PendingBatchRead(cmd, false, key, targets);
                distinctPrivateConvIds.add(convId);
            } else if (convId.startsWith("g:")) {
                ConversationVisibilityResolver.UserConversationKey key =
                        new ConversationVisibilityResolver.UserConversationKey(userId, convId);
                pendingByIndex[i] = new PendingBatchRead(cmd, true, key, List.of(userId));
                distinctGroupKeys.add(key);
            } else {
                results.set(i, acknowledge(userId, convId, cmd.getReadSeq()));
            }
        }

        Map<String, Long> privateWatermarks = distinctPrivateConvIds.isEmpty()
                ? Map.of()
                : visibilityResolver.resolvePrivateAckWatermarksBatch(
                        distinctPrivateConvIds, messageHistoryQueryService);

        Map<ConversationVisibilityResolver.UserConversationKey, ConversationVisibilityResolver.GroupReadAccess> groupAccessByKey =
                distinctGroupKeys.isEmpty()
                        ? Map.of()
                        : visibilityResolver.resolveGroupReadAccessBatch(distinctGroupKeys);
        Map<ConversationVisibilityResolver.UserConversationKey, ConversationVisibilityResolver.GroupReadAccess> authorizedGroupAccess =
                new LinkedHashMap<>();
        for (Map.Entry<ConversationVisibilityResolver.UserConversationKey,
                ConversationVisibilityResolver.GroupReadAccess> entry : groupAccessByKey.entrySet()) {
            if (entry.getValue() != null && entry.getValue().authorized()) {
                authorizedGroupAccess.put(entry.getKey(), entry.getValue());
            }
        }
        Map<ConversationVisibilityResolver.UserConversationKey, ConversationVisibilityResolver.AckWatermark> groupWatermarks =
                authorizedGroupAccess.isEmpty()
                        ? Map.of()
                        : visibilityResolver.resolveGroupAckWatermarksBatch(
                                authorizedGroupAccess, messageHistoryQueryService);

        List<AdvanceReadCandidate> advanceCandidates = new ArrayList<>(size);
        List<ConversationStateStore.ReadAdvanceIfPresentInput> hotInputs = new ArrayList<>(size);

        for (int i = 0; i < size; i++) {
            PendingBatchRead item = pendingByIndex[i];
            if (item == null) {
                continue;
            }
            ReadAckCommand cmd = item.command();
            long knownMaxSeq;
            if (item.group()) {
                ConversationVisibilityResolver.GroupReadAccess access = groupAccessByKey.get(item.key());
                if (access == null || !access.authorized()) {
                    ImMetrics.readAdvance("not_found");
                    continue;
                }
                ConversationVisibilityResolver.AckWatermark watermark = groupWatermarks.get(item.key());
                if (watermark == null || !watermark.authorized()) {
                    ImMetrics.readAdvance("not_found");
                    continue;
                }
                knownMaxSeq = watermark.publishedMaxSeq();
            } else {
                knownMaxSeq = privateWatermarks.getOrDefault(cmd.getConversationId(), 0L);
            }

            if (knownMaxSeq <= 0L) {
                ImMetrics.readAdvance("unchanged");
                results.set(i, result(cmd.getUserId(), cmd.getConversationId(), 0L, false, List.of()));
                continue;
            }
            advanceCandidates.add(new AdvanceReadCandidate(i, cmd, knownMaxSeq, item.targets()));
            hotInputs.add(new ConversationStateStore.ReadAdvanceIfPresentInput(
                    cmd.getUserId(), cmd.getConversationId(), cmd.getReadSeq(), knownMaxSeq));
        }

        if (advanceCandidates.isEmpty()) {
            return results;
        }

        List<ConversationStateStore.ReadState> hotStates =
                conversationStateStore.advanceReadSeqIfPresentBatch(hotInputs);
        ConversationStateStore.ReadState[] finalStates =
                new ConversationStateStore.ReadState[advanceCandidates.size()];
        List<Integer> coldCandidateIndices = new ArrayList<>();
        Map<String, LinkedHashSet<String>> coldConvIdsByUser = new LinkedHashMap<>();

        for (int k = 0; k < advanceCandidates.size(); k++) {
            ConversationStateStore.ReadState hotState =
                    (hotStates != null && k < hotStates.size()) ? hotStates.get(k) : null;
            if (hotState != null) {
                finalStates[k] = hotState;
            } else {
                coldCandidateIndices.add(k);
                ReadAckCommand cmd = advanceCandidates.get(k).command();
                coldConvIdsByUser.computeIfAbsent(cmd.getUserId(), ignored -> new LinkedHashSet<>())
                        .add(cmd.getConversationId());
            }
        }

        if (!coldCandidateIndices.isEmpty()) {
            Map<ConversationVisibilityResolver.UserConversationKey, Long> persistedReadSeqs =
                    visibilityResolver.loadPersistedReadSeqsBatch(coldConvIdsByUser);
            List<ConversationStateStore.ReadAdvanceOnlyInput> coldInputs =
                    new ArrayList<>(coldCandidateIndices.size());
            for (int idx : coldCandidateIndices) {
                AdvanceReadCandidate candidate = advanceCandidates.get(idx);
                ReadAckCommand cmd = candidate.command();
                long knownReadSeq = persistedReadSeqs.getOrDefault(
                        new ConversationVisibilityResolver.UserConversationKey(
                                cmd.getUserId(), cmd.getConversationId()),
                        0L);
                coldInputs.add(new ConversationStateStore.ReadAdvanceOnlyInput(
                        cmd.getUserId(),
                        cmd.getConversationId(),
                        cmd.getReadSeq(),
                        knownReadSeq,
                        candidate.knownMaxSeq()));
            }
            List<ConversationStateStore.ReadState> coldStates =
                    conversationStateStore.advanceReadSeqOnlyBatch(coldInputs);
            for (int j = 0; j < coldCandidateIndices.size(); j++) {
                int candidateIndex = coldCandidateIndices.get(j);
                finalStates[candidateIndex] =
                        (coldStates != null && j < coldStates.size()) ? coldStates.get(j) : null;
            }
        }

        for (int k = 0; k < advanceCandidates.size(); k++) {
            AdvanceReadCandidate candidate = advanceCandidates.get(k);
            ConversationStateStore.ReadState state = finalStates[k];
            if (state == null) {
                continue;
            }
            ReadAckCommand cmd = candidate.command();
            results.set(candidate.index(), completeAcknowledge(
                    cmd.getUserId(),
                    cmd.getConversationId(),
                    cmd.getReadSeq(),
                    state,
                    candidate.knownMaxSeq(),
                    candidate.targets()));
        }
        return results;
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
