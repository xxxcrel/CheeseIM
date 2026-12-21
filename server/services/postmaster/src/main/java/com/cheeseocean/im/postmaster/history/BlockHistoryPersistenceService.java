package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 历史块持久化：按 (conversationId, blockNo) 分桶落库，
 * 提交后移除在途承诺 seq 并单调推进会话 {@code durableSeq} 水位；
 * 若检测到已越过 {@code durableSeq} 的迟到历史补写，写入幂等 {@code HISTORY_GAP_REPAIRED} 控制事件
 * 并失效非发送方热未读缓存，确保旧游标设备可发现并补齐迟到消息。
 *
 * @author xxxcrel
 */
@Service
public class BlockHistoryPersistenceService {

    private static final Logger log = CommonLoggers.POSTMASTER;
    private static final long GAP_REPAIR_EVENT_TTL_MS = Duration.ofDays(7).toMillis();

    private final MessageHistoryRepository messageHistoryRepository;
    private final ConversationStateStore conversationStateStore;
    private final ConversationControlEventRepository controlEventRepository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    public BlockHistoryPersistenceService(
            MessageHistoryRepository messageHistoryRepository,
            ObjectProvider<ConversationStateStore> conversationStateStoreProvider,
            ObjectProvider<ConversationControlEventRepository> controlEventRepositoryProvider) {
        this(
                messageHistoryRepository,
                conversationStateStoreProvider == null ? null : conversationStateStoreProvider.getIfAvailable(),
                controlEventRepositoryProvider == null ? null : controlEventRepositoryProvider.getIfAvailable());
    }

    public BlockHistoryPersistenceService(MessageHistoryRepository messageHistoryRepository) {
        this(messageHistoryRepository, (ConversationStateStore) null, (ConversationControlEventRepository) null);
    }

    BlockHistoryPersistenceService(
            MessageHistoryRepository messageHistoryRepository,
            ConversationStateStore conversationStateStore,
            ConversationControlEventRepository controlEventRepository) {
        this.messageHistoryRepository = messageHistoryRepository;
        this.conversationStateStore = conversationStateStore;
        this.controlEventRepository = controlEventRepository;
    }

    public void persist(HistoryEvent event) {
        messageHistoryRepository.persist(event);
        if (event != null) {
            reconcileAfterPersist(List.of(event));
        }
    }

    public void persistBatch(List<HistoryEvent> events) {
        messageHistoryRepository.persistBatch(events);
        reconcileAfterPersist(events);
    }

    private void reconcileAfterPersist(List<HistoryEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        Map<String, List<Message>> messagesByConv = new LinkedHashMap<>();
        Map<String, List<Long>> persistedSeqsByConv = new LinkedHashMap<>();
        Map<String, Long> maxSeqByConv = new LinkedHashMap<>();
        for (HistoryEvent event : events) {
            if (event == null || event.getConversationId() == null || event.getConversationId().isBlank()
                    || event.getMessages() == null || event.getMessages().isEmpty()) {
                continue;
            }
            String convId = event.getConversationId();
            List<Message> convMessages = messagesByConv.computeIfAbsent(convId, ignored -> new ArrayList<>());
            List<Long> convSeqs = persistedSeqsByConv.computeIfAbsent(convId, ignored -> new ArrayList<>());
            long maxSeq = 0L;
            for (Message message : event.getMessages()) {
                if (message != null && message.getSeq() != null && message.getSeq() > 0L) {
                    convMessages.add(message);
                    convSeqs.add(message.getSeq());
                    if (message.getSeq() > maxSeq) {
                        maxSeq = message.getSeq();
                    }
                }
            }
            if (maxSeq > 0L) {
                maxSeqByConv.merge(convId, maxSeq, Math::max);
            }
        }
        if (maxSeqByConv.isEmpty()) {
            return;
        }

        Map<String, Long> priorDurableSeqs = readPriorDurableSeqs(new ArrayList<>(maxSeqByConv.keySet()));
        completePendingAndAdvanceDurable(persistedSeqsByConv, maxSeqByConv);
        emitLateGapRepairsIfNeeded(messagesByConv, priorDurableSeqs);
    }

    private Map<String, Long> readPriorDurableSeqs(List<String> conversationIds) {
        if (conversationStateStore == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        try {
            Map<String, Long> batch = conversationStateStore.getConversationDurableSeqBatch(conversationIds);
            return batch == null ? Map.of() : batch;
        } catch (RuntimeException exception) {
            log.warn("读取历史落盘前 durableSeq 失败，conversations={}", conversationIds.size(), exception);
            return Map.of();
        }
    }

    private void completePendingAndAdvanceDurable(
            Map<String, List<Long>> persistedSeqsByConv,
            Map<String, Long> maxSeqByConv) {
        if (conversationStateStore == null) {
            return;
        }
        try {
            conversationStateStore.completePendingHistorySeqsBatch(persistedSeqsByConv);
        } catch (RuntimeException exception) {
            log.warn("清理已落盘历史待提交 seq 失败，conversations={}", persistedSeqsByConv.size(), exception);
        }
        try {
            conversationStateStore.advanceConversationDurableSeqBatch(maxSeqByConv);
        } catch (RuntimeException exception) {
            // 历史已持久化落库，Redis 水位推进失败仅记告警，不回滚已提交批次。
            log.warn("推进会话历史 durableSeq 水位失败，conversations={}", maxSeqByConv.size(), exception);
        }
    }

    private void emitLateGapRepairsIfNeeded(
            Map<String, List<Message>> messagesByConv,
            Map<String, Long> priorDurableSeqs) {
        if (priorDurableSeqs == null || priorDurableSeqs.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<String, List<Message>> entry : messagesByConv.entrySet()) {
            String convId = entry.getKey();
            Long priorDurable = priorDurableSeqs.get(convId);
            if (priorDurable == null || priorDurable <= 0L) {
                continue;
            }
            long minLateSeq = Long.MAX_VALUE;
            long maxLateSeq = 0L;
            List<String> lateServerMsgIds = new ArrayList<>();
            Set<String> lateSenders = new LinkedHashSet<>();
            for (Message message : entry.getValue()) {
                if (message == null || message.getSeq() == null || message.getSeq() <= 0L) {
                    continue;
                }
                long seq = message.getSeq();
                if (seq < priorDurable) {
                    minLateSeq = Math.min(minLateSeq, seq);
                    maxLateSeq = Math.max(maxLateSeq, seq);
                    if (message.getServerMsgId() != null && !message.getServerMsgId().isBlank()) {
                        lateServerMsgIds.add(message.getServerMsgId());
                    }
                    if (message.getSenderId() != null && !message.getSenderId().isBlank()) {
                        lateSenders.add(message.getSenderId());
                    }
                }
            }
            if (maxLateSeq <= 0L) {
                continue;
            }
            List<String> participants = resolveDirectOrNotificationParticipants(convId);
            invalidateNonSenderUnread(convId, participants, lateSenders);
            appendGapRepairControlEvent(convId, minLateSeq, maxLateSeq, lateServerMsgIds, participants, now);
        }
    }

    private void invalidateNonSenderUnread(
            String convId,
            List<String> participants,
            Set<String> lateSenders) {
        if (conversationStateStore == null || participants.isEmpty()) {
            return;
        }
        List<String> recipients = participants.stream()
                .filter(userId -> !lateSenders.contains(userId))
                .toList();
        if (recipients.isEmpty()) {
            return;
        }
        try {
            conversationStateStore.invalidateUnreadBatch(recipients, convId);
        } catch (RuntimeException exception) {
            log.warn("迟到历史补写后失效热未读失败: conversationId={}", convId, exception);
        }
    }

    private void appendGapRepairControlEvent(
            String convId,
            long beginSeq,
            long endSeq,
            List<String> serverMsgIds,
            List<String> targetUserIds,
            long now) {
        if (controlEventRepository == null || targetUserIds.isEmpty()) {
            return;
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("conversationId", convId);
            body.put("beginSeq", beginSeq);
            body.put("endSeq", endSeq);
            body.put("serverMsgIds", serverMsgIds);
            ConversationControlEvent event = new ConversationControlEvent();
            event.setEventId("gap:" + convId + ":" + beginSeq + ":" + endSeq);
            event.setConversationId(convId);
            event.setType(ControlEventTypeEnum.HISTORY_GAP_REPAIRED);
            event.setTargetUserIds(targetUserIds);
            event.setPayload(objectMapper.writeValueAsString(body));
            event.setCreatedAt(now);
            event.setExpiresAt(now + GAP_REPAIR_EVENT_TTL_MS);
            controlEventRepository.append(event);
        } catch (Exception exception) {
            log.warn("迟到历史补写写入缺口修复控制事件失败: conversationId={}, range=[{}, {}]",
                    convId, beginSeq, endSeq, exception);
        }
    }

    private List<String> resolveDirectOrNotificationParticipants(String convId) {
        if (convId == null || convId.isBlank()) {
            return List.of();
        }
        if (convId.startsWith("s:")) {
            String[] parts = convId.split(":");
            if (parts.length == 3 && !parts[1].isBlank() && !parts[2].isBlank()) {
                return parts[1].equals(parts[2]) ? List.of(parts[1]) : List.of(parts[1], parts[2]);
            }
        }
        if (convId.startsWith("n:")) {
            String userId = convId.substring(2);
            if (!userId.isBlank()) {
                return List.of(userId);
            }
        }
        return List.of();
    }
}
