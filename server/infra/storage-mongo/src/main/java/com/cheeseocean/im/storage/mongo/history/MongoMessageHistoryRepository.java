package com.cheeseocean.im.storage.mongo.history;

import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.AttachmentMetadata;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.util.BlockIndexUtil;
import com.cheeseocean.im.storage.mongo.history.document.AttachmentMetadataDoc;
import com.cheeseocean.im.storage.mongo.history.document.MessageBlockDoc;
import com.cheeseocean.im.storage.mongo.history.document.MessageIdMappingDoc;
import com.cheeseocean.im.storage.mongo.history.document.MessageMutationDoc;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.bulk.BulkWriteError;
import org.bson.types.Binary;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.BulkOperationException;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Mongo 历史存储 adapter，集中维护 collection、索引、批量写和模型转换语义。
 *
 * @author xxxcrel
 */
public class MongoMessageHistoryRepository implements MessageHistoryRepository {

    private static final int DUPLICATE_KEY_ERROR_CODE = 11000;
    private static final int UNREAD_SCAN_PAGE_BLOCKS = 64;
    static final int MAX_PAGE_LIMIT = 500;
    static final int MAX_RECENT_BLOCK_WINDOWS = 16;
    static final int MAX_RANGE_SCAN_BLOCKS = 16;

    private final MongoTemplate mongoTemplate;
    private final ObjectMapper objectMapper;

    public MongoMessageHistoryRepository(MongoTemplate mongoTemplate, ObjectMapper objectMapper) {
        this.mongoTemplate = mongoTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public void persist(HistoryEvent event) {
        if (event == null) {
            return;
        }
        persistBatch(List.of(event));
    }

    @Override
    public void persistBatch(List<HistoryEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        Map<BlockKey, List<Message>> byBlock = new LinkedHashMap<>();
        Map<String, List<Message>> messagesByConversation = new LinkedHashMap<>();
        for (HistoryEvent event : events) {
            if (event == null) {
                continue;
            }
            List<Message> messages = event.getMessages();
            if (messages == null || messages.isEmpty()) {
                continue;
            }
            String conversationId = event.getConversationId();
            if (conversationId == null || conversationId.isBlank()) {
                throw new IllegalArgumentException("HistoryEvent requires conversationId");
            }
            List<Message> convMessages = messagesByConversation.computeIfAbsent(
                    conversationId, ignored -> new ArrayList<>());
            for (Message message : messages) {
                if (message == null) {
                    continue;
                }
                convMessages.add(message);
                BlockKey blockKey = new BlockKey(conversationId, BlockIndexUtil.blockNo(message.getSeq()));
                byBlock.computeIfAbsent(blockKey, ignored -> new ArrayList<>()).add(message);
            }
        }
        if (byBlock.isEmpty()) {
            return;
        }

        BulkOperations blocks = mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED,
                MessageBlockDoc.class);
        BulkOperations mappings = mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED,
                MessageIdMappingDoc.class);
        BulkOperations attachments = null;
        Instant now = Instant.now();

        for (Map.Entry<BlockKey, List<Message>> entry : byBlock.entrySet()) {
            String conversationId = entry.getKey().conversationId();
            long blockNo = entry.getKey().blockNo();
            long start = blockNo * BlockIndexUtil.BLOCK_SIZE + 1L;
            Update update = new Update()
                    .setOnInsert("_id", conversationId + ":" + blockNo)
                    .setOnInsert("conversationId", conversationId)
                    .setOnInsert("blockNo", blockNo)
                    .setOnInsert("createdAt", now)
                    .setOnInsert("startSeq", start)
                    .setOnInsert("endSeq", start + BlockIndexUtil.BLOCK_SIZE - 1)
                    .set("updatedAt", now);
            // 批内同 seq 重放去重后再组装 Update.set，避免 Spring Data Update 对同槽位重复 set 抛异常进入 DLT。
            Map<Integer, Message> dedupedBySlot = new LinkedHashMap<>(entry.getValue().size());
            for (Message message : entry.getValue()) {
                dedupedBySlot.putIfAbsent(BlockIndexUtil.index(message.getSeq()), message);
            }
            dedupedBySlot.forEach((slotIndex, message) -> update.set("messages." + slotIndex, slot(message)));
            blocks.upsert(Query.query(Criteria.where("_id")
                    .is(conversationId + ":" + blockNo)
                    .and("conversationId").is(conversationId)), update);
        }

        for (Map.Entry<String, List<Message>> entry : messagesByConversation.entrySet()) {
            String conversationId = entry.getKey();
            for (Message message : entry.getValue()) {
                // clientMsgId 只在发送者范围内稳定，映射身份必须与发送 inbox 保持同一作用域；
                // upsert 携带 conversationId 匹配 {conversationId: "hashed"} 分片键，实现单分片强唯一。
                String mappingId = mappingId(conversationId, message.getSenderId(), message.getClientMsgId());
                mappings.upsert(Query.query(Criteria.where("_id").is(mappingId)
                                .and("conversationId").is(conversationId)),
                        new Update()
                                .setOnInsert("createdAt", now)
                                .setOnInsert("conversationId", conversationId)
                                .setOnInsert("clientMsgId", message.getClientMsgId())
                                .setOnInsert("serverMsgId", message.getServerMsgId())
                                .setOnInsert("seq", message.getSeq())
                                .setOnInsert("senderId", message.getSenderId())
                                .setOnInsert("sendTime", message.getSendTime()));
                if (message.getContentType() != null && message.getContentType().hasAttachment()) {
                    String attachmentId = attachmentId(message.getContent());
                    if (attachmentId != null) {
                        if (attachments == null) {
                            attachments = mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED,
                                    AttachmentMetadataDoc.class);
                        }
                        attachments.upsert(Query.query(Criteria.where("_id").is(attachmentId)),
                                new Update()
                                        .setOnInsert("createdAt", now)
                                        .setOnInsert("conversationId", conversationId)
                                        .setOnInsert("serverMsgId", message.getServerMsgId())
                                        .setOnInsert("clientMsgId", message.getClientMsgId())
                                        .setOnInsert("seq", message.getSeq())
                                        .setOnInsert("senderId", message.getSenderId())
                                        .setOnInsert("contentType", message.getContentType().getCode())
                                        .setOnInsert("sendTime", message.getSendTime()));
                    }
                }
            }
        }
        // 先写 message_block 与附件元数据，再写 mapping：
        // 避免 block 失败留下幽灵 mapping，也避免单条 mapping 冲突阻断同批健康消息落块。
        blocks.execute();
        if (attachments != null) {
            attachments.execute();
        }
        executeMappingsBatchIdempotently(messagesByConversation, mappings);
    }

    static String mappingId(String conversationId, String senderId, String clientMsgId) {
        if (conversationId == null || conversationId.isBlank()
                || senderId == null || senderId.isBlank()
                || clientMsgId == null || clientMsgId.isBlank()) {
            throw new IllegalArgumentException(
                    "MessageIdMapping requires non-blank conversationId, senderId, and clientMsgId");
        }
        if (senderId.indexOf(':') < 0 && clientMsgId.indexOf(':') < 0) {
            return conversationId + ":" + senderId + ":" + clientMsgId;
        }
        return "v2:" + conversationId.length() + ":" + conversationId
                + ":" + senderId.length() + ":" + senderId
                + ":" + clientMsgId.length() + ":" + clientMsgId;
    }

    private void executeMappingsBatchIdempotently(
            Map<String, List<Message>> messagesByConversation,
            BulkOperations mappings) {
        try {
            mappings.execute();
        } catch (BulkOperationException ex) {
            if (!isDuplicateKeyOnly(ex)) {
                throw ex;
            }
            if (!allBatchMappingsMatchStoredIdentity(messagesByConversation)) {
                throw new HistoryIdentityConflictException("Conflicting message_id_mapping identity", ex);
            }
        } catch (DuplicateKeyException ex) {
            if (!allBatchMappingsMatchStoredIdentity(messagesByConversation)) {
                throw new HistoryIdentityConflictException("Conflicting message_id_mapping identity", ex);
            }
        }
    }

    private boolean isDuplicateKeyOnly(BulkOperationException ex) {
        List<BulkWriteError> errors = ex.getErrors();
        if (errors == null || errors.isEmpty()) {
            return false;
        }
        for (BulkWriteError error : errors) {
            if (error == null || error.getCode() != DUPLICATE_KEY_ERROR_CODE) {
                return false;
            }
        }
        return true;
    }

    private boolean allBatchMappingsMatchStoredIdentity(Map<String, List<Message>> messagesByConversation) {
        for (Map.Entry<String, List<Message>> entry : messagesByConversation.entrySet()) {
            if (!allMappingsMatchStoredIdentity(entry.getKey(), entry.getValue())) {
                return false;
            }
        }
        return true;
    }

    private boolean allMappingsMatchStoredIdentity(String conversationId, List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return true;
        }
        // 单次 _id $in 批查替代逐条 findOne，缺失条目仅对旧 ID 形态回退点查，消除 O(2N) 串行 RTT。
        List<String> expectedIds = new ArrayList<>(messages.size());
        for (Message message : messages) {
            expectedIds.add(mappingId(conversationId, message.getSenderId(), message.getClientMsgId()));
        }
        List<MessageIdMappingDoc> fetched = mongoTemplate.find(
                Query.query(Criteria.where("_id").in(expectedIds).and("conversationId").is(conversationId)),
                MessageIdMappingDoc.class);
        Map<String, MessageIdMappingDoc> byId = new LinkedHashMap<>(fetched == null ? 0 : fetched.size());
        if (fetched != null) {
            for (MessageIdMappingDoc doc : fetched) {
                if (doc != null && doc.getId() != null) {
                    byId.put(doc.getId(), doc);
                }
            }
        }
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            MessageIdMappingDoc doc = byId.get(expectedIds.get(i));
            MessageIdMapping existing = doc != null
                    ? toModel(doc)
                    : findMappingByClientMessageId(conversationId, message.getSenderId(), message.getClientMsgId());
            if (existing == null
                    || !Objects.equals(existing.getServerMsgId(), message.getServerMsgId())
                    || !Objects.equals(existing.getSeq(), message.getSeq())) {
                return false;
            }
        }
        return true;
    }

    private record BlockKey(String conversationId, long blockNo) {
    }

    @Override
    public List<MessageSlot> findRecentMessages(String conversationId, int limit) {
        return findRecentMessages(conversationId, limit, 0L, null);
    }

    @Override
    public List<MessageSlot> findRecentMessages(
            String conversationId,
            int limit,
            long minSeq,
            List<MemberVersionRange> visibleVersionRanges) {
        if (conversationId == null || conversationId.isBlank() || limit <= 0) {
            return List.of();
        }
        if (visibleVersionRanges != null && visibleVersionRanges.isEmpty()) {
            return List.of();
        }
        int effectiveLimit = Math.min(limit, MAX_PAGE_LIMIT);
        MessageBlockDoc latest = mongoTemplate.findOne(Query.query(Criteria.where("conversationId")
                        .is(conversationId))
                .with(Sort.by(Sort.Direction.DESC, "blockNo")).limit(1), MessageBlockDoc.class);
        if (latest == null || latest.getBlockNo() == null) {
            return List.of();
        }
        List<MessageSlot> collected = new ArrayList<>(effectiveLimit);
        long cursor = latest.getBlockNo();
        long minBlockNo = minSeq > 0L ? BlockIndexUtil.blockNo(minSeq + 1L) : 0L;
        int windows = 0;
        int size = Math.max(1, (int) Math.ceil((double) effectiveLimit / BlockIndexUtil.BLOCK_SIZE));
        while (cursor >= minBlockNo && collected.size() < effectiveLimit && windows++ < MAX_RECENT_BLOCK_WINDOWS) {
            long begin = Math.max(minBlockNo, cursor - size + 1);
            List<MessageBlockDoc> page = mongoTemplate.find(Query.query(Criteria.where("conversationId")
                                    .is(conversationId).and("blockNo").gte(begin).lte(cursor))
                            .with(Sort.by(Sort.Direction.DESC, "blockNo")), MessageBlockDoc.class);
            for (MessageBlockDoc block : page) {
                if (block == null || block.getMessages() == null) {
                    continue;
                }
                for (MessageSlot slot : block.getMessages()) {
                    if (slot == null || slot.getSeq() == null || slot.getSeq() <= minSeq) {
                        continue;
                    }
                    if (!matchesVersionRanges(slot, visibleVersionRanges)) {
                        continue;
                    }
                    collected.add(normalizeSlot(slot));
                }
            }
            cursor = begin - 1;
        }
        collected.sort(Comparator.comparing(MessageSlot::getSeq, Comparator.nullsLast(Long::compareTo)).reversed());
        return collected.size() > effectiveLimit ? new ArrayList<>(collected.subList(0, effectiveLimit)) : collected;
    }

    @Override
    public MessageRangeSlice findMessagesBySeqRange(
            String conversationId,
            long beginSeq,
            long endSeq,
            int limit) {
        return findMessagesBySeqRange(conversationId, beginSeq, endSeq, limit, null);
    }

    @Override
    public MessageRangeSlice findMessagesBySeqRange(
            String conversationId,
            long beginSeq,
            long endSeq,
            int limit,
            List<MemberVersionRange> visibleVersionRanges) {
        if (conversationId == null || conversationId.isBlank()
                || beginSeq <= 0L || endSeq <= 0L || endSeq < beginSeq || limit <= 0) {
            return new MessageRangeSlice(List.of(), Math.max(0L, beginSeq - 1L), true, 0);
        }
        if (visibleVersionRanges != null && visibleVersionRanges.isEmpty()) {
            return new MessageRangeSlice(List.of(), endSeq, true, 0);
        }
        int effectiveLimit = Math.min(limit, MAX_PAGE_LIMIT);
        int perProbeBlocks = Math.min(
                MAX_RANGE_SCAN_BLOCKS,
                Math.max(2, (int) Math.ceil((double) effectiveLimit / BlockIndexUtil.BLOCK_SIZE) + 1));

        List<MessageSlot> collected = new ArrayList<>(Math.min(effectiveLimit, BlockIndexUtil.BLOCK_SIZE));
        long cursorSeq = beginSeq;
        long coveredEndSeq = beginSeq - 1L;
        int scannedBlocks = 0;
        boolean completed = false;
        boolean limitHit = false;

        while (scannedBlocks < MAX_RANGE_SCAN_BLOCKS && cursorSeq <= endSeq) {
            int remainingBudget = MAX_RANGE_SCAN_BLOCKS - scannedBlocks;
            int batchBudget = Math.min(perProbeBlocks, remainingBudget);
            int probeLimit = batchBudget == Integer.MAX_VALUE ? Integer.MAX_VALUE : batchBudget + 1;
            List<MessageBlockDoc> fetched = mongoTemplate.find(
                    Query.query(Criteria.where("conversationId").is(conversationId)
                                    .and("blockNo").gte(BlockIndexUtil.blockNo(cursorSeq))
                                    .lte(BlockIndexUtil.blockNo(endSeq)))
                            .with(Sort.by(Sort.Direction.ASC, "blockNo"))
                            .limit(probeLimit),
                    MessageBlockDoc.class);
            if (fetched == null || fetched.isEmpty()) {
                coveredEndSeq = endSeq;
                completed = true;
                break;
            }
            boolean hasMoreBlocks = fetched.size() > batchBudget;
            List<MessageBlockDoc> page = hasMoreBlocks ? fetched.subList(0, batchBudget) : fetched;
            for (MessageBlockDoc block : page) {
                if (block == null) {
                    continue;
                }
                scannedBlocks++;
                List<MessageSlot> slots = block.getMessages();
                if (slots != null) {
                    for (MessageSlot slot : slots) {
                        if (slot == null || slot.getSeq() == null) {
                            continue;
                        }
                        long seq = slot.getSeq();
                        if (seq < cursorSeq || seq > endSeq) {
                            continue;
                        }
                        if (!matchesVersionRanges(slot, visibleVersionRanges)) {
                            continue;
                        }
                        if (collected.size() >= effectiveLimit) {
                            limitHit = true;
                            coveredEndSeq = collected.get(collected.size() - 1).getSeq();
                            break;
                        }
                        collected.add(normalizeSlot(slot));
                    }
                }
                if (limitHit) {
                    break;
                }
                long blockEndSeq = resolveBlockEndSeq(block, cursorSeq);
                coveredEndSeq = Math.max(coveredEndSeq, Math.min(endSeq, blockEndSeq));
                cursorSeq = coveredEndSeq + 1L;
                if (coveredEndSeq >= endSeq) {
                    completed = true;
                    break;
                }
                if (collected.size() >= effectiveLimit) {
                    limitHit = true;
                    break;
                }
            }
            if (limitHit || completed) {
                break;
            }
            if (!hasMoreBlocks) {
                coveredEndSeq = endSeq;
                completed = true;
                break;
            }
        }

        if (!completed && coveredEndSeq >= endSeq) {
            completed = true;
        }
        return new MessageRangeSlice(collected, coveredEndSeq, completed, scannedBlocks);
    }

    private long resolveBlockEndSeq(MessageBlockDoc block, long fallbackSeq) {
        if (block.getEndSeq() != null && block.getEndSeq() > 0L) {
            return block.getEndSeq();
        }
        if (block.getBlockNo() != null && block.getBlockNo() >= 0L) {
            return (block.getBlockNo() + 1L) * BlockIndexUtil.BLOCK_SIZE;
        }
        long maxSlotSeq = fallbackSeq;
        if (block.getMessages() != null) {
            for (MessageSlot slot : block.getMessages()) {
                if (slot != null && slot.getSeq() != null && slot.getSeq() > maxSlotSeq) {
                    maxSlotSeq = slot.getSeq();
                }
            }
        }
        return maxSlotSeq;
    }

    @Override
    public MessageSlot findSlot(String conversationId, long seq) {
        MessageBlockDoc block = mongoTemplate.findOne(Query.query(Criteria.where("_id")
                        .is(BlockIndexUtil.docId(conversationId, seq))
                        .and("conversationId").is(conversationId)), MessageBlockDoc.class);
        if (block == null) return null;
        return block.getMessages().stream()
                .filter(slot -> slot != null && Long.valueOf(seq).equals(slot.getSeq()))
                .map(this::normalizeSlot)
                .findFirst()
                .orElse(null);
    }

    @Override
    public AttachmentMetadata findAttachmentMetadata(String attachmentId) {
        return toModel(mongoTemplate.findById(attachmentId, AttachmentMetadataDoc.class));
    }

    @Override
    public Map<String, AttachmentMetadata> findAttachmentMetadataBatch(Collection<String> attachmentIds) {
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return Map.of();
        }
        List<String> valid = attachmentIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (valid.isEmpty()) {
            return Map.of();
        }
        Query query = Query.query(Criteria.where("_id").in(valid));
        Map<String, AttachmentMetadata> result = new LinkedHashMap<>(valid.size());
        for (AttachmentMetadataDoc doc : mongoTemplate.find(query, AttachmentMetadataDoc.class)) {
            AttachmentMetadata model = toModel(doc);
            if (model != null && model.getId() != null) {
                result.put(model.getId(), model);
            }
        }
        return result;
    }

    @Override
    public List<MessageMutation> findRevokedMutations(List<String> serverMsgIds) {
        Set<String> ids = new HashSet<>();
        for (String id : serverMsgIds) {
            if (id != null && !id.isBlank()) ids.add(id + ":REVOKED");
        }
        if (ids.isEmpty()) return List.of();
        return mongoTemplate.find(Query.query(Criteria.where("_id").in(ids)), MessageMutationDoc.class)
                .stream().map(this::toModel).toList();
    }

    @Override
    public MessageIdMapping findMappingByServerMessageId(String serverMsgId) {
        if (serverMsgId == null || serverMsgId.isBlank()) {
            return null;
        }
        return toModel(mongoTemplate.findOne(Query.query(Criteria.where("serverMsgId").is(serverMsgId)),
                MessageIdMappingDoc.class));
    }

    @Override
    public MessageIdMapping findMappingByClientMessageId(
            String conversationId,
            String senderId,
            String clientMsgId) {
        if (conversationId == null || conversationId.isBlank()
                || senderId == null || senderId.isBlank()
                || clientMsgId == null || clientMsgId.isBlank()) {
            return null;
        }
        MessageIdMappingDoc byId = mongoTemplate.findOne(
                Query.query(Criteria.where("_id").is(mappingId(conversationId, senderId, clientMsgId))
                        .and("conversationId").is(conversationId)),
                MessageIdMappingDoc.class);
        if (byId != null) {
            return toModel(byId);
        }
        // 兼容历史遗留无 senderId 后缀 _id 文档，按完整三元组过滤确保不会跨发送者命中。
        MessageIdMappingDoc byTuple = mongoTemplate.findOne(
                Query.query(Criteria.where("conversationId").is(conversationId)
                        .and("senderId").is(senderId)
                        .and("clientMsgId").is(clientMsgId)),
                MessageIdMappingDoc.class);
        return toModel(byTuple);
    }

    @Override
    public Map<ClientMessageIdentity, MessageIdMapping> findMappingsByClientIdentities(
            Collection<ClientMessageIdentity> identities) {
        if (identities == null || identities.isEmpty()) {
            return Map.of();
        }
        Map<String, ClientMessageIdentity> idToIdentity = new LinkedHashMap<>(identities.size());
        for (ClientMessageIdentity identity : identities) {
            if (identity == null || identity.conversationId() == null || identity.conversationId().isBlank()
                    || identity.senderId() == null || identity.senderId().isBlank()
                    || identity.clientMsgId() == null || identity.clientMsgId().isBlank()) {
                continue;
            }
            idToIdentity.putIfAbsent(
                    mappingId(identity.conversationId(), identity.senderId(), identity.clientMsgId()),
                    identity);
        }
        if (idToIdentity.isEmpty()) {
            return Map.of();
        }
        List<MessageIdMappingDoc> docs = mongoTemplate.find(
                Query.query(Criteria.where("_id").in(idToIdentity.keySet())),
                MessageIdMappingDoc.class);
        Map<ClientMessageIdentity, MessageIdMapping> result = new LinkedHashMap<>(idToIdentity.size());
        if (docs != null) {
            for (MessageIdMappingDoc doc : docs) {
                if (doc != null && doc.getId() != null) {
                    ClientMessageIdentity identity = idToIdentity.get(doc.getId());
                    if (identity != null && identity.conversationId().equals(doc.getConversationId())) {
                        result.put(identity, toModel(doc));
                    }
                }
            }
        }
        return result;
    }

    @Override
    public Map<ConversationSeqKey, MessageSlot> findSlotsBatch(Collection<ConversationSeqKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return Map.of();
        }
        Map<String, Set<Long>> seqsByConv = new LinkedHashMap<>();
        Set<String> blockIds = new LinkedHashSet<>();
        for (ConversationSeqKey key : keys) {
            if (key == null || key.conversationId() == null || key.conversationId().isBlank() || key.seq() <= 0L) {
                continue;
            }
            seqsByConv.computeIfAbsent(key.conversationId(), ignored -> new HashSet<>()).add(key.seq());
            blockIds.add(BlockIndexUtil.docId(key.conversationId(), key.seq()));
        }
        if (blockIds.isEmpty()) {
            return Map.of();
        }
        List<MessageBlockDoc> blocks = mongoTemplate.find(
                Query.query(Criteria.where("_id").in(blockIds)),
                MessageBlockDoc.class);
        Map<ConversationSeqKey, MessageSlot> result = new LinkedHashMap<>();
        if (blocks != null) {
            for (MessageBlockDoc block : blocks) {
                if (block == null || block.getConversationId() == null || block.getMessages() == null) {
                    continue;
                }
                Set<Long> wanted = seqsByConv.get(block.getConversationId());
                if (wanted == null) {
                    continue;
                }
                for (MessageSlot slot : block.getMessages()) {
                    if (slot != null && slot.getSeq() != null && wanted.contains(slot.getSeq())) {
                        result.put(new ConversationSeqKey(block.getConversationId(), slot.getSeq()), slot);
                    }
                }
            }
        }
        return result;
    }

    @Override
    public Map<String, MessageIdMapping> findMappingsByServerMessageIds(Collection<String> serverMsgIds) {
        if (serverMsgIds == null || serverMsgIds.isEmpty()) {
            return Map.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (String serverMsgId : serverMsgIds) {
            if (serverMsgId != null && !serverMsgId.isBlank()) {
                ids.add(serverMsgId);
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<MessageIdMappingDoc> docs = mongoTemplate.find(
                Query.query(Criteria.where("serverMsgId").in(ids)),
                MessageIdMappingDoc.class);
        Map<String, MessageIdMapping> mappings = new LinkedHashMap<>();
        for (MessageIdMappingDoc doc : docs) {
            if (doc != null && doc.getServerMsgId() != null) {
                mappings.putIfAbsent(doc.getServerMsgId(), toModel(doc));
            }
        }
        return mappings;
    }

    @Override
    public Set<Long> findExistingSeqs(String conversationId, Collection<Long> seqs) {
        if (conversationId == null || conversationId.isBlank() || seqs == null || seqs.isEmpty()) {
            return Set.of();
        }
        Set<Long> targetSeqs = new HashSet<>();
        Set<String> blockIds = new LinkedHashSet<>();
        for (Long seq : seqs) {
            if (seq != null && seq > 0L) {
                targetSeqs.add(seq);
                blockIds.add(BlockIndexUtil.docId(conversationId, seq));
            }
        }
        if (targetSeqs.isEmpty()) {
            return Set.of();
        }
        List<MessageBlockDoc> blocks = mongoTemplate.find(
                Query.query(Criteria.where("_id").in(blockIds).and("conversationId").is(conversationId)),
                MessageBlockDoc.class);
        Set<Long> present = new HashSet<>();
        for (MessageBlockDoc block : blocks) {
            if (block == null || block.getMessages() == null) {
                continue;
            }
            for (MessageSlot slot : block.getMessages()) {
                if (slot != null && slot.getSeq() != null && targetSeqs.contains(slot.getSeq())) {
                    present.add(slot.getSeq());
                }
            }
        }
        return present;
    }

    @Override
    public long countUnreadMessages(String conversationId, String readerUserId, long afterSeq, long upToSeq) {
        return countUnreadMessages(conversationId, readerUserId, afterSeq, upToSeq, null);
    }

    @Override
    public long countUnreadMessages(
            String conversationId,
            String readerUserId,
            long afterSeq,
            long upToSeq,
            List<MemberVersionRange> visibleVersionRanges) {
        if (conversationId == null || conversationId.isBlank()
                || readerUserId == null || readerUserId.isBlank()
                || upToSeq <= afterSeq) {
            return 0L;
        }
        if (visibleVersionRanges != null && visibleVersionRanges.isEmpty()) {
            return 0L;
        }
        long beginSeq = Math.max(1L, afterSeq + 1L);
        long endBlockNo = BlockIndexUtil.blockNo(upToSeq);
        long cursorBlockNo = BlockIndexUtil.blockNo(beginSeq);
        long unreadCount = 0L;
        while (cursorBlockNo <= endBlockNo) {
            List<MessageBlockDoc> docs = mongoTemplate.find(
                    Query.query(Criteria.where("conversationId").is(conversationId)
                                    .and("blockNo").gte(cursorBlockNo).lte(endBlockNo))
                            .with(Sort.by(Sort.Direction.ASC, "blockNo"))
                            .limit(UNREAD_SCAN_PAGE_BLOCKS),
                    MessageBlockDoc.class);
            if (docs == null || docs.isEmpty()) {
                break;
            }
            List<String> candidateServerMsgIds = new ArrayList<>();
            long pageCandidates = 0L;
            long lastBlockNo = cursorBlockNo;
            for (MessageBlockDoc doc : docs) {
                if (doc == null) {
                    continue;
                }
                if (doc.getBlockNo() != null && doc.getBlockNo() > lastBlockNo) {
                    lastBlockNo = doc.getBlockNo();
                }
                for (MessageSlot slot : doc.getMessages()) {
                    if (slot == null || slot.getSeq() == null) {
                        continue;
                    }
                    long seq = slot.getSeq();
                    if (seq <= afterSeq || seq > upToSeq) {
                        continue;
                    }
                    if (!matchesVersionRanges(slot, visibleVersionRanges)) {
                        continue;
                    }
                    if (!countsTowardUnread(slot, readerUserId)) {
                        continue;
                    }
                    pageCandidates++;
                    if (slot.getServerMsgId() != null && !slot.getServerMsgId().isBlank()) {
                        candidateServerMsgIds.add(slot.getServerMsgId());
                    }
                }
            }
            long revokedCount = 0L;
            if (!candidateServerMsgIds.isEmpty()) {
                List<MessageMutation> revoked = findRevokedMutations(candidateServerMsgIds);
                if (revoked != null && !revoked.isEmpty()) {
                    Set<String> revokedIds = new HashSet<>();
                    for (MessageMutation mutation : revoked) {
                        if (mutation != null && mutation.getServerMsgId() != null) {
                            revokedIds.add(mutation.getServerMsgId());
                        }
                    }
                    for (String serverMsgId : candidateServerMsgIds) {
                        if (revokedIds.contains(serverMsgId)) {
                            revokedCount++;
                        }
                    }
                }
            }
            unreadCount += Math.max(0L, pageCandidates - revokedCount);
            if (docs.size() < UNREAD_SCAN_PAGE_BLOCKS || lastBlockNo >= endBlockNo) {
                break;
            }
            cursorBlockNo = lastBlockNo + 1L;
        }
        return unreadCount;
    }

    private boolean countsTowardUnread(MessageSlot slot, String readerUserId) {
        if (readerUserId.equals(slot.getSenderId())) {
            return false;
        }
        if (slot.getStatus() != null && slot.getStatus() == MessageStatus.REVOKED.getCode()) {
            return false;
        }
        return slot.getOptions() == null || !Boolean.FALSE.equals(slot.getOptions().getNeedUnreadCount());
    }

    @Override
    public long findMaxPersistedSeq(String conversationId, List<MemberVersionRange> visibleVersionRanges) {
        if (conversationId == null || conversationId.isBlank()) {
            return 0L;
        }
        if (visibleVersionRanges != null && visibleVersionRanges.isEmpty()) {
            return 0L;
        }
        MessageBlockDoc latest = mongoTemplate.findOne(Query.query(Criteria.where("conversationId")
                        .is(conversationId))
                .with(Sort.by(Sort.Direction.DESC, "blockNo")).limit(1), MessageBlockDoc.class);
        if (latest == null || latest.getBlockNo() == null) {
            return 0L;
        }
        long cursor = latest.getBlockNo();
        while (cursor >= 0L) {
            long begin = Math.max(0L, cursor - UNREAD_SCAN_PAGE_BLOCKS + 1L);
            List<MessageBlockDoc> page = mongoTemplate.find(
                    Query.query(Criteria.where("conversationId").is(conversationId)
                                    .and("blockNo").gte(begin).lte(cursor))
                            .with(Sort.by(Sort.Direction.DESC, "blockNo")),
                    MessageBlockDoc.class);
            long maxSeq = 0L;
            if (page != null) {
                for (MessageBlockDoc block : page) {
                    if (block == null || block.getMessages() == null) {
                        continue;
                    }
                    for (MessageSlot slot : block.getMessages()) {
                        if (slot == null || slot.getSeq() == null || slot.getSeq() <= maxSeq) {
                            continue;
                        }
                        if (matchesVersionRanges(slot, visibleVersionRanges)) {
                            maxSeq = slot.getSeq();
                        }
                    }
                }
            }
            if (maxSeq > 0L) {
                return maxSeq;
            }
            if (begin == 0L) {
                break;
            }
            cursor = begin - 1L;
        }
        return 0L;
    }

    private static boolean matchesVersionRanges(MessageSlot slot, List<MemberVersionRange> visibleVersionRanges) {
        if (visibleVersionRanges == null) {
            return true;
        }
        return slot != null && MemberVersionRange.anyContains(visibleVersionRanges, slot.getMembershipVersion());
    }

    @Override
    public MessageMutation findMutationById(String mutationId) {
        return toModel(mongoTemplate.findById(mutationId, MessageMutationDoc.class));
    }

    @Override
    public MessageMutation upsertMutation(MessageMutation mutation) {
        try {
            Criteria filter = Criteria.where("_id").is(mutation.getId());
            if (mutation.getConversationId() != null && !mutation.getConversationId().isBlank()) {
                // 包含分片键 conversationId，避免分片 MongoDB upsert 触发 ShardKeyNotFound。
                filter.and("conversationId").is(mutation.getConversationId());
            }
            return toModel(mongoTemplate.findAndModify(
                    Query.query(filter),
                    new Update()
                            .setOnInsert("serverMsgId", mutation.getServerMsgId())
                            .setOnInsert("conversationId", mutation.getConversationId())
                            .setOnInsert("mutationType", mutation.getMutationType())
                            .setOnInsert("operatorUserId", mutation.getOperatorUserId())
                            .setOnInsert("operatorName", mutation.getOperatorName())
                            .setOnInsert("targetSenderId", mutation.getTargetSenderId())
                            .setOnInsert("targetSenderName", mutation.getTargetSenderName())
                            .setOnInsert("reason", mutation.getReason())
                            .setOnInsert("mutationVersion", mutation.getMutationVersion())
                            .setOnInsert("createdAt", mutation.getCreatedAt()),
                    FindAndModifyOptions.options().upsert(true).returnNew(true), MessageMutationDoc.class));
        } catch (DuplicateKeyException ignored) {
            // 并发撤回可能同时尝试插入同一确定性 _id；adapter 在持久化边界收敛为幂等读取。
            return findMutationById(mutation.getId());
        }
    }

    @Override
    public List<MessageMutation> findMutationsAfter(
            String conversationId, Instant afterCreatedAt,
            String afterMutationId, int limit) {
        Criteria afterCursor = new Criteria().orOperator(
                Criteria.where("createdAt").gt(afterCreatedAt),
                new Criteria().andOperator(Criteria.where("createdAt").is(afterCreatedAt),
                        Criteria.where("_id").gt(afterMutationId == null ? "" : afterMutationId)));
        return mongoTemplate.find(Query.query(Criteria.where("conversationId").is(conversationId)
                                .andOperator(afterCursor))
                        .with(Sort.by(Sort.Direction.ASC, "createdAt")
                                .and(Sort.by(Sort.Direction.ASC, "_id")))
                        .limit(limit), MessageMutationDoc.class)
                .stream().map(this::toModel).toList();
    }

    private MessageIdMapping toModel(MessageIdMappingDoc document) {
        if (document == null) return null;
        MessageIdMapping model = new MessageIdMapping();
        model.setId(document.getId());
        model.setConversationId(document.getConversationId());
        model.setClientMsgId(document.getClientMsgId());
        model.setServerMsgId(document.getServerMsgId());
        model.setSeq(document.getSeq());
        model.setSenderId(document.getSenderId());
        model.setSendTime(document.getSendTime());
        model.setCreatedAt(document.getCreatedAt());
        return model;
    }

    private MessageMutation toModel(MessageMutationDoc document) {
        if (document == null) return null;
        MessageMutation model = new MessageMutation();
        model.setId(document.getId());
        model.setServerMsgId(document.getServerMsgId());
        model.setConversationId(document.getConversationId());
        model.setMutationType(document.getMutationType());
        model.setOperatorUserId(document.getOperatorUserId());
        model.setOperatorName(document.getOperatorName());
        model.setTargetSenderId(document.getTargetSenderId());
        model.setTargetSenderName(document.getTargetSenderName());
        model.setReason(document.getReason());
        model.setMutationVersion(document.getMutationVersion());
        model.setCreatedAt(document.getCreatedAt());
        return model;
    }

    private AttachmentMetadata toModel(AttachmentMetadataDoc document) {
        if (document == null) return null;
        AttachmentMetadata model = new AttachmentMetadata();
        model.setId(document.getId());
        model.setConversationId(document.getConversationId());
        model.setServerMsgId(document.getServerMsgId());
        model.setClientMsgId(document.getClientMsgId());
        model.setSeq(document.getSeq());
        model.setSenderId(document.getSenderId());
        model.setContentType(document.getContentType());
        model.setSendTime(document.getSendTime());
        model.setCreatedAt(document.getCreatedAt());
        return model;
    }

    /** Mongo 在 Object 字段上可能返回 BSON Binary；端口边界统一规范为 byte[]。 */
    private MessageSlot normalizeSlot(MessageSlot slot) {
        if (slot != null && slot.getContent() instanceof Binary binary) {
            slot.setContent(binary.getData());
        }
        return slot;
    }

    private String attachmentId(byte[] content) {
        try {
            String id = content == null ? null : objectMapper.readTree(content).path("attachmentId").asText(null);
            return id == null || id.isBlank() ? null : id;
        } catch (Exception ignored) {
            return null;
        }
    }

    private MessageSlot slot(Message message) {
        MessageSlot slot = new MessageSlot();
        slot.setSeq(message.getSeq());
        slot.setClientMsgId(message.getClientMsgId());
        slot.setServerMsgId(message.getServerMsgId());
        slot.setSenderId(message.getSenderId());
        slot.setSenderName(message.getSenderNickName());
        slot.setReceiverId(message.getReceiverId());
        slot.setGroupId(message.getGroupId());
        slot.setSessionType(message.getChatType() == null ? null : message.getChatType().getCode());
        slot.setContentType(message.getContentType() == null ? null : message.getContentType().getCode());
        slot.setContent(message.getContent());
        slot.setSendTime(message.getSendTime());
        slot.setCreateTime(message.getCreateTime());
        slot.setStatus(message.getStatus() == null ? null : message.getStatus().getCode());
        slot.setPlatformType(message.getPlatformType() == null ? null : message.getPlatformType().getCode());
        slot.setUniqueId(message.getUniqueId());
        slot.setSource(message.getSource() == null ? null : message.getSource().getCode());
        slot.setMembershipVersion(Math.max(0L, message.getMembershipVersion()));
        slot.setOptions(message.getOptions());
        slot.setAttributes(message.getAttributes());
        return slot;
    }
}
