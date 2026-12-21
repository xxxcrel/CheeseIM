package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.business.domain.ConversationSequence;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationSequenceDoc;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link ConversationSequenceRepository} 的 MongoDB 只读与可见下界仓储实现。
 *
 * <p>会话 {@code maxSeq} 分配由 {@code MongoMessageHistoryRepository#commitBatch} 在历史多文档事务内完成，
 * 此实现仅保留只读诊断查询与 {@code minSeq} 更新。</p>
 *
 * @author xxxcrel
 */
public class ConversationSequenceRepositoryImpl implements ConversationSequenceRepository {

    private final MongoTemplate mongoTemplate;

    public ConversationSequenceRepositoryImpl(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public long getMaxSeq(String conversationId) {
        ConversationSequence range = find(conversationId);
        return range == null ? 0L : range.getMaxSeq();
    }

    @Override
    public Map<String, Long> getMaxSeqBatch(List<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        List<String> validIds = conversationIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (validIds.isEmpty()) {
            return Map.of();
        }
        Query query = Query.query(Criteria.where("_id").in(validIds));
        List<ConversationSequenceDoc> docs = mongoTemplate.find(query, ConversationSequenceDoc.class);
        Map<String, Long> result = new LinkedHashMap<>(docs.size());
        for (ConversationSequenceDoc doc : docs) {
            if (doc != null && doc.getConversationId() != null && doc.getMaxSeq() > 0L) {
                result.put(doc.getConversationId(), doc.getMaxSeq());
            }
        }
        return result;
    }

    @Override
    public void setMinSeq(String conversationId, long seq) {
        upsertSeq(conversationId, "minSeq", seq, "maxSeq", 0L);
    }

    @Override
    public long getMinSeq(String conversationId) {
        ConversationSequence range = find(conversationId);
        return range == null ? 0L : range.getMinSeq();
    }

    @Override
    public ConversationSequence find(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        Query query = Query.query(Criteria.where("_id").is(conversationId));
        ConversationSequenceDoc doc = mongoTemplate.findOne(query, ConversationSequenceDoc.class);
        if (doc == null) {
            return null;
        }
        ConversationSequence range = new ConversationSequence();
        range.setConversationId(doc.getConversationId());
        range.setMaxSeq(doc.getMaxSeq());
        range.setMinSeq(doc.getMinSeq());
        return range;
    }

    private void upsertSeq(String conversationId, String seqField, long seq, String defaultField, long defaultValue) {
        if (conversationId == null || conversationId.isBlank()) {
            throw new IllegalArgumentException("conversationId required");
        }
        if (seq < 0L) {
            throw new IllegalArgumentException(seqField + " must be non-negative: " + seq);
        }
        // maxSeq/minSeq 分开维护，但首次写入时要保证另一侧字段及 lockVersion 存在。
        Query query = Query.query(Criteria.where("_id").is(conversationId));
        Update update = new Update()
                .setOnInsert("_id", conversationId)
                .setOnInsert("conversationId", conversationId)
                .setOnInsert(defaultField, defaultValue)
                .setOnInsert("lockVersion", 0L)
                .set(seqField, seq);
        mongoTemplate.upsert(query, update, ConversationSequenceDoc.class);
    }
}
