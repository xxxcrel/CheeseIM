package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 历史块持久化：按 (conversationId, blockNo) 分桶落库，
 * 提交后单调推进会话 {@code durableSeq} 水位，防止历史异步写入滞后导致拉取游标跳过未落库消息。
 *
 * @author xxxcrel
 */
@Service
public class BlockHistoryPersistenceService {

    private static final Logger log = CommonLoggers.POSTMASTER;

    private final MessageHistoryRepository messageHistoryRepository;
    private final ConversationStateStore conversationStateStore;

    @Autowired
    public BlockHistoryPersistenceService(
            MessageHistoryRepository messageHistoryRepository,
            ObjectProvider<ConversationStateStore> conversationStateStoreProvider) {
        this.messageHistoryRepository = messageHistoryRepository;
        this.conversationStateStore = conversationStateStoreProvider == null
                ? null : conversationStateStoreProvider.getIfAvailable();
    }

    public BlockHistoryPersistenceService(MessageHistoryRepository messageHistoryRepository) {
        this.messageHistoryRepository = messageHistoryRepository;
        this.conversationStateStore = null;
    }

    public void persist(HistoryEvent event) {
        messageHistoryRepository.persist(event);
        if (event != null) {
            advanceDurableSeqs(List.of(event));
        }
    }

    public void persistBatch(List<HistoryEvent> events) {
        messageHistoryRepository.persistBatch(events);
        advanceDurableSeqs(events);
    }

    private void advanceDurableSeqs(List<HistoryEvent> events) {
        if (conversationStateStore == null || events == null || events.isEmpty()) {
            return;
        }
        Map<String, Long> maxSeqByConv = new LinkedHashMap<>();
        for (HistoryEvent event : events) {
            if (event == null || event.getConversationId() == null || event.getConversationId().isBlank()
                    || event.getMessages() == null) {
                continue;
            }
            long maxSeq = 0L;
            for (Message message : event.getMessages()) {
                if (message != null && message.getSeq() != null && message.getSeq() > maxSeq) {
                    maxSeq = message.getSeq();
                }
            }
            if (maxSeq > 0L) {
                maxSeqByConv.merge(event.getConversationId(), maxSeq, Math::max);
            }
        }
        if (maxSeqByConv.isEmpty()) {
            return;
        }
        try {
            conversationStateStore.advanceConversationDurableSeqBatch(maxSeqByConv);
        } catch (RuntimeException exception) {
            // 历史已持久化落库，Redis 水位推进失败仅记告警，不回滚已提交批次。
            log.warn("推进会话历史 durableSeq 水位失败，conversations={}", maxSeqByConv.size(), exception);
        }
    }
}
