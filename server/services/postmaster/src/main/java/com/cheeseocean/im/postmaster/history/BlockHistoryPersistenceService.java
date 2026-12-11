package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 历史块持久化：按 (conversationId, blockNo) 分桶后，
 * 用 unordered bulk（message block + attachment metadata + id mapping）落 Mongo，
 * 支持跨会话批量合并往返并严格保证先块后映射顺序；upsert 以确定性 _id 幂等。
 *
 * @author xxxcrel
 */
@Service
public class BlockHistoryPersistenceService {

    private final MessageHistoryRepository messageHistoryRepository;

    public BlockHistoryPersistenceService(MessageHistoryRepository messageHistoryRepository) {
        this.messageHistoryRepository = messageHistoryRepository;
    }

    public void persist(HistoryEvent event) {
        messageHistoryRepository.persist(event);
    }

    public void persistBatch(List<HistoryEvent> events) {
        messageHistoryRepository.persistBatch(events);
    }
}
