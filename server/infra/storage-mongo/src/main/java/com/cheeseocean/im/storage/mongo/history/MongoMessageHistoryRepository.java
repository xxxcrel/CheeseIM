package com.cheeseocean.im.storage.mongo.history;

import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.history.HistoryIntegrityException;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.MessageSlotSnapshotSupport;
import com.cheeseocean.im.common.core.history.model.AttachmentMetadata;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.send.MessageSendFingerprint;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator.BatchAllocationItem;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator.BatchAllocationPlan;
import com.cheeseocean.im.common.core.util.BlockIndexUtil;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationSequenceDoc;
import com.cheeseocean.im.storage.mongo.history.document.AttachmentMetadataDoc;
import com.cheeseocean.im.storage.mongo.history.document.MessageBlockDoc;
import com.cheeseocean.im.storage.mongo.history.document.MessageIdMappingDoc;
import com.cheeseocean.im.storage.mongo.history.document.MessageMutationDoc;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.MongoException;
import org.bson.types.Binary;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Mongo 历史存储 adapter，集中维护 collection、索引、多文档事务原子提交与模型转换语义。
 *
 * @author xxxcrel
 */
public class MongoMessageHistoryRepository implements MessageHistoryRepository {

    private static final int WRITE_CONFLICT_ERROR_CODE = 112;
    private static final int MAX_TRANSACTION_ATTEMPTS = 5;
    private static final long BASE_RETRY_BACKOFF_MS = 10L;
    private static final int UNREAD_SCAN_PAGE_BLOCKS = 64;
    static final int MAX_PAGE_LIMIT = 500;
    static final int MAX_RECENT_BLOCK_WINDOWS = 16;
    static final int MAX_RANGE_SCAN_BLOCKS = 16;

    private final MongoTemplate mongoTemplate;
    private final ObjectMapper objectMapper;
    private final TransactionOperations transactionOperations;
    private final ConversationSeqAllocator conversationSeqAllocator;
    private final long historyRetentionMillis;

    public MongoMessageHistoryRepository(MongoTemplate mongoTemplate, ObjectMapper objectMapper) {
        this(mongoTemplate, objectMapper, null, new ConversationSeqAllocator(), 0L);
    }

    public MongoMessageHistoryRepository(
            MongoTemplate mongoTemplate,
            ObjectMapper objectMapper,
            TransactionOperations transactionOperations,
            ConversationSeqAllocator conversationSeqAllocator) {
        this(mongoTemplate, objectMapper, transactionOperations, conversationSeqAllocator, 0L);
    }

    public MongoMessageHistoryRepository(
            MongoTemplate mongoTemplate,
            ObjectMapper objectMapper,
            TransactionOperations transactionOperations,
            ConversationSeqAllocator conversationSeqAllocator,
            long historyRetentionMillis) {
        this.mongoTemplate = Objects.requireNonNull(mongoTemplate, "mongoTemplate");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.transactionOperations = transactionOperations;
        this.conversationSeqAllocator = conversationSeqAllocator == null
                ? new ConversationSeqAllocator()
                : conversationSeqAllocator;
        this.historyRetentionMillis = Math.max(0L, historyRetentionMillis);
    }

    @Override
    public List<HistoryCommitResult> commitBatch(List<HistoryCommitInput> inputs) {
        if (transactionOperations == null) {
            throw new IllegalStateException(
                    "MongoDB atomic history commit requires replica-set multi-document transactions");
        }
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        PreparedBatch prepared = prepareBatch(inputs);
        int attempt = 0;
        while (true) {
            attempt++;
            try {
                List<HistoryCommitResult> committed = transactionOperations.execute(
                        status -> executeCommitInTransaction(prepared));
                return committed == null ? List.of() : committed;
            } catch (RuntimeException ex) {
                if (attempt >= MAX_TRANSACTION_ATTEMPTS || !isRetryableTransactionError(ex)) {
                    throw ex;
                }
                sleepRetryBackoff(attempt);
            }
        }
    }

    @Override
    public long findCommittedMaxSeq(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return 0L;
        }
        ConversationSequenceDoc doc = mongoTemplate.findOne(
                Query.query(Criteria.where("_id").is(conversationId)),
                ConversationSequenceDoc.class);
        return doc == null ? 0L : Math.max(0L, doc.getMaxSeq());
    }

    @Override
    public Map<String, Long> findCommittedMaxSeqBatch(Collection<String> conversationIds) {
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
        List<ConversationSequenceDoc> docs = mongoTemplate.find(
                Query.query(Criteria.where("_id").in(validIds)),
                ConversationSequenceDoc.class);
        Map<String, Long> results = new LinkedHashMap<>(validIds.size());
        if (docs != null) {
            for (ConversationSequenceDoc doc : docs) {
                if (doc == null || doc.getMaxSeq() <= 0L) {
                    continue;
                }
                String conversationId = doc.getConversationId() != null && !doc.getConversationId().isBlank()
                        ? doc.getConversationId()
                        : doc.getId();
                if (conversationId != null && !conversationId.isBlank()) {
                    results.put(conversationId, doc.getMaxSeq());
                }
            }
        }
        return results;
    }

    @Override
    public long findMinSeq(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return 0L;
        }
        ConversationSequenceDoc doc = mongoTemplate.findOne(
                Query.query(Criteria.where("_id").is(conversationId)),
                ConversationSequenceDoc.class);
        return doc == null ? 0L : Math.max(0L, doc.getMinSeq());
    }

    @Override
    public void setMinSeq(String conversationId, long minSeq) {
        if (conversationId == null || conversationId.isBlank()) {
            throw new IllegalArgumentException("conversationId must not be blank");
        }
        if (minSeq < 0L) {
            throw new IllegalArgumentException("minSeq must be non-negative: " + minSeq);
        }
        mongoTemplate.upsert(
                Query.query(Criteria.where("_id").is(conversationId)),
                new Update()
                        .setOnInsert("_id", conversationId)
                        .setOnInsert("conversationId", conversationId)
                        .setOnInsert("maxSeq", 0L)
                        .setOnInsert("lockVersion", 0L)
                        .set("minSeq", minSeq),
                ConversationSequenceDoc.class);
    }

    private PreparedBatch prepareBatch(List<HistoryCommitInput> inputs) {
        List<PreparedItem> items = new ArrayList<>(inputs.size());
        Map<ClientMessageIdentity, String> seenFingerprints = new LinkedHashMap<>(inputs.size());
        Set<String> conversationIds = new LinkedHashSet<>();
        for (HistoryCommitInput input : inputs) {
            if (input == null) {
                throw new IllegalArgumentException("HistoryCommitInput must not be null");
            }
            ClientMessageIdentity identity = input.identity();
            String firstFingerprint = seenFingerprints.get(identity);
            if (firstFingerprint == null) {
                seenFingerprints.put(identity, input.payloadFingerprint());
            } else if (!Objects.equals(firstFingerprint, input.payloadFingerprint())) {
                throw new HistoryIdentityConflictException(
                        input.originalIndex(),
                        "Conflicting payloadFingerprint in batch for identity=" + identity);
            }
            Message message = input.message();
            String mappingId = mappingId(
                    input.conversationId(),
                    message.getSenderId(),
                    message.getClientMsgId());
            String attachmentId = (message.getContentType() != null && message.getContentType().hasAttachment())
                    ? attachmentId(message.getContent())
                    : null;
            items.add(new PreparedItem(input, identity, mappingId, attachmentId));
            conversationIds.add(input.conversationId());
        }
        List<String> sortedConversationIds = conversationIds.stream()
                .sorted(String::compareTo)
                .toList();
        return new PreparedBatch(items, sortedConversationIds);
    }

    private List<HistoryCommitResult> executeCommitInTransaction(PreparedBatch prepared) {
        long nowMillis = System.currentTimeMillis();
        Instant now = Instant.ofEpochMilli(nowMillis);

        // 按升序会话标识锁定 conversation_sequence，触发并发写入写冲突保护并避免死锁。
        Map<String, Long> lockedMaxSeqByConversation =
                new LinkedHashMap<>(prepared.sortedConversationIds().size());
        for (String conversationId : prepared.sortedConversationIds()) {
            Query lockQuery = Query.query(Criteria.where("_id").is(conversationId));
            Update lockUpdate = new Update()
                    .setOnInsert("_id", conversationId)
                    .setOnInsert("conversationId", conversationId)
                    .setOnInsert("maxSeq", 0L)
                    .setOnInsert("minSeq", 0L)
                    .inc("lockVersion", 1L);
            ConversationSequenceDoc seqDoc = mongoTemplate.findAndModify(
                    lockQuery,
                    lockUpdate,
                    FindAndModifyOptions.options().upsert(true).returnNew(true),
                    ConversationSequenceDoc.class);
            long lockedMaxSeq = seqDoc == null ? 0L : Math.max(0L, seqDoc.getMaxSeq());
            lockedMaxSeqByConversation.put(conversationId, lockedMaxSeq);
        }

        // 在同一事务内批量查询既有映射，仅对命中的身份批查历史槽位与撤回状态。
        Map<ClientMessageIdentity, MessageIdMapping> existingMappings =
                fetchMappingsInTransaction(prepared.sortedConversationIds(), prepared.items());
        Set<ConversationSeqKey> hitSlotKeys = new LinkedHashSet<>();
        List<String> hitServerMsgIds = new ArrayList<>();
        for (MessageIdMapping mapping : existingMappings.values()) {
            if (mapping == null) {
                continue;
            }
            if (mapping.getSeq() != null && mapping.getSeq() > 0L && mapping.getConversationId() != null) {
                hitSlotKeys.add(new ConversationSeqKey(mapping.getConversationId(), mapping.getSeq()));
            }
            if (mapping.getServerMsgId() != null && !mapping.getServerMsgId().isBlank()) {
                hitServerMsgIds.add(mapping.getServerMsgId());
            }
        }
        Map<ConversationSeqKey, MessageSlot> hitSlots = hitSlotKeys.isEmpty()
                ? Map.of()
                : findSlotsBatch(hitSlotKeys);
        Set<String> revokedServerMsgIds = new HashSet<>();
        if (!hitServerMsgIds.isEmpty()) {
            List<MessageMutation> mutations = findRevokedMutations(hitServerMsgIds);
            if (mutations != null) {
                for (MessageMutation mutation : mutations) {
                    if (mutation != null && mutation.getServerMsgId() != null) {
                        revokedServerMsgIds.add(mutation.getServerMsgId());
                    }
                }
            }
        }

        HistoryCommitResult[] results = new HistoryCommitResult[prepared.items().size()];
        List<BatchAllocationItem> newAllocationItems = new ArrayList<>();
        Map<BatchAllocationItem, PreparedItem> firstNewItemByAllocKey = new LinkedHashMap<>();
        List<Integer> newItemPositions = new ArrayList<>();

        for (int i = 0; i < prepared.items().size(); i++) {
            PreparedItem item = prepared.items().get(i);
            MessageIdMapping existing = existingMappings.get(item.identity());
            if (existing != null) {
                results[i] = verifyAndBuildReplayResult(
                        item, existing, hitSlots, revokedServerMsgIds, nowMillis);
            } else {
                if (item.input().replayOnly()) {
                    throw new HistoryIdentityConflictException(
                            item.input().originalIndex(),
                            "Replay-only history identity is missing its committed mapping=" + item.identity());
                }
                if (item.input().message().getChatType() == ChatType.GROUP
                        && item.input().candidateMembershipVersion() <= 0L) {
                    throw new IllegalStateException(
                            "New group history message requires a positive membership version; retry after membership state is available");
                }
                BatchAllocationItem allocItem = new BatchAllocationItem(
                        item.input().conversationId(),
                        item.mappingId());
                newAllocationItems.add(allocItem);
                firstNewItemByAllocKey.putIfAbsent(allocItem, item);
                newItemPositions.add(i);
            }
        }

        if (!newAllocationItems.isEmpty()) {
            BatchAllocationPlan plan = conversationSeqAllocator.assignBatchSeqs(
                    lockedMaxSeqByConversation, newAllocationItems);
            Map<BatchAllocationItem, NewMessageSnapshot> committedNewSnapshots =
                    persistNewMessagesInTransaction(
                            prepared.sortedConversationIds(),
                            firstNewItemByAllocKey,
                            plan,
                            now,
                            nowMillis);

            Set<BatchAllocationItem> emittedFirstOccurrence = new HashSet<>(firstNewItemByAllocKey.size());
            for (int idx = 0; idx < newItemPositions.size(); idx++) {
                int pos = newItemPositions.get(idx);
                BatchAllocationItem allocItem = newAllocationItems.get(idx);
                PreparedItem item = prepared.items().get(pos);
                NewMessageSnapshot snapshot = committedNewSnapshots.get(allocItem);
                HistoryCommitStatus status = emittedFirstOccurrence.add(allocItem)
                        ? HistoryCommitStatus.NEWLY_COMMITTED
                        : HistoryCommitStatus.REPLAYED_EXISTING;
                results[pos] = new HistoryCommitResult(
                        item.input().originalIndex(),
                        item.input().conversationId(),
                        item.input().message().getSenderId(),
                        item.input().message().getClientMsgId(),
                        snapshot.serverMsgId(),
                        snapshot.seq(),
                        snapshot.sendTime(),
                        snapshot.slot().getMembershipVersion(),
                        item.input().payloadFingerprint(),
                        status,
                        snapshot.slot());
            }
        }

        return Arrays.asList(results);
    }

    private Map<ClientMessageIdentity, MessageIdMapping> fetchMappingsInTransaction(
            List<String> sortedConversationIds,
            List<PreparedItem> items) {
        Map<String, ClientMessageIdentity> identityByMappingId = new LinkedHashMap<>(items.size());
        Set<ClientMessageIdentity> targetIdentities = new LinkedHashSet<>(items.size());
        for (PreparedItem item : items) {
            identityByMappingId.putIfAbsent(item.mappingId(), item.identity());
            targetIdentities.add(item.identity());
        }
        List<MessageIdMappingDoc> fetched = mongoTemplate.find(
                Query.query(Criteria.where("_id").in(identityByMappingId.keySet())
                        .and("conversationId").in(sortedConversationIds)),
                MessageIdMappingDoc.class);
        Map<ClientMessageIdentity, MessageIdMapping> result = new LinkedHashMap<>(targetIdentities.size());
        if (fetched != null) {
            for (MessageIdMappingDoc doc : fetched) {
                if (doc == null) {
                    continue;
                }
                MessageIdMapping model = toModel(doc);
                ClientMessageIdentity identity = doc.getId() != null
                        ? identityByMappingId.get(doc.getId())
                        : null;
                if (identity == null && doc.getConversationId() != null
                        && doc.getSenderId() != null && doc.getClientMsgId() != null) {
                    ClientMessageIdentity tuple = new ClientMessageIdentity(
                            doc.getConversationId(), doc.getSenderId(), doc.getClientMsgId());
                    if (targetIdentities.contains(tuple)) {
                        identity = tuple;
                    }
                }
                if (identity != null && Objects.equals(identity.conversationId(), doc.getConversationId())) {
                    result.putIfAbsent(identity, model);
                }
            }
        }
        return result;
    }

    private HistoryCommitResult verifyAndBuildReplayResult(
            PreparedItem item,
            MessageIdMapping existing,
            Map<ConversationSeqKey, MessageSlot> hitSlots,
            Set<String> revokedServerMsgIds,
            long nowMillis) {
        HistoryCommitInput input = item.input();
        Message incoming = input.message();
        if (existing.getSeq() == null || existing.getSeq() <= 0L
                || existing.getServerMsgId() == null || existing.getServerMsgId().isBlank()) {
            throw new HistoryIntegrityException(
                    input.originalIndex(),
                    input.conversationId(),
                    incoming.getClientMsgId(),
                    "Persisted message_id_mapping missing valid seq or serverMsgId");
        }
        MessageSlot slot = hitSlots.get(new ConversationSeqKey(input.conversationId(), existing.getSeq()));
        if (slot != null) {
            if (!Objects.equals(existing.getServerMsgId(), slot.getServerMsgId())
                    || !Objects.equals(existing.getSeq(), slot.getSeq())
                    || (slot.getSenderId() != null && !Objects.equals(existing.getSenderId(), slot.getSenderId()))
                    || (slot.getClientMsgId() != null
                    && !Objects.equals(existing.getClientMsgId(), slot.getClientMsgId()))) {
                throw new HistoryIntegrityException(
                        input.originalIndex(),
                        input.conversationId(),
                        incoming.getClientMsgId(),
                        "Persisted message_id_mapping conflicts with message_block slot for seq=" + existing.getSeq());
            }
            if (!MessageSendFingerprint.matchesPersisted(input.payloadFingerprint(), incoming, existing, slot)) {
                throw new HistoryIdentityConflictException(
                        input.originalIndex(),
                        "Conflicting payload for existing message identity=" + item.identity());
            }
            boolean revoked = revokedServerMsgIds.contains(existing.getServerMsgId())
                    || Objects.equals(slot.getStatus(), MessageStatus.REVOKED.getCode());
            long sendTime = slot.getSendTime() != null
                    ? slot.getSendTime()
                    : (existing.getSendTime() != null ? existing.getSendTime() : safeSendTime(incoming, nowMillis));
            String fingerprint = resolvePersistedFingerprint(
                    existing.getPayloadFingerprint(), input.payloadFingerprint());
            return new HistoryCommitResult(
                    input.originalIndex(),
                    input.conversationId(),
                    incoming.getSenderId(),
                    incoming.getClientMsgId(),
                    existing.getServerMsgId(),
                    existing.getSeq(),
                    sendTime,
                    Math.max(0L, slot.getMembershipVersion()),
                    fingerprint,
                    revoked ? HistoryCommitStatus.REPLAYED_REVOKED : HistoryCommitStatus.REPLAYED_EXISTING,
                    slot);
        }

        // 槽位缺失：先核对已保存指纹，再按明确保留期判断是否可证明已过期，严禁猜测过期或重新分号。
        if (existing.getPayloadFingerprint() != null && !existing.getPayloadFingerprint().isBlank()
                && !Objects.equals(input.payloadFingerprint(), existing.getPayloadFingerprint())) {
            throw new HistoryIdentityConflictException(
                    input.originalIndex(),
                    "Conflicting payloadFingerprint for existing message identity=" + item.identity());
        }
        if (isProvablyRetentionExpired(existing, nowMillis)) {
            long sendTime = existing.getSendTime() != null
                    ? existing.getSendTime()
                    : safeSendTime(incoming, nowMillis);
            String fingerprint = resolvePersistedFingerprint(
                    existing.getPayloadFingerprint(), input.payloadFingerprint());
            return new HistoryCommitResult(
                    input.originalIndex(),
                    input.conversationId(),
                    incoming.getSenderId(),
                    incoming.getClientMsgId(),
                    existing.getServerMsgId(),
                    existing.getSeq(),
                    sendTime,
                    0L,
                    fingerprint,
                    HistoryCommitStatus.REPLAYED_EXPIRED,
                    null);
        }
        throw new HistoryIntegrityException(
                input.originalIndex(),
                input.conversationId(),
                incoming.getClientMsgId(),
                "Missing message_block slot for mapping serverMsgId=" + existing.getServerMsgId()
                        + ", seq=" + existing.getSeq());
    }

    private Map<BatchAllocationItem, NewMessageSnapshot> persistNewMessagesInTransaction(
            List<String> sortedConversationIds,
            Map<BatchAllocationItem, PreparedItem> firstNewItemByAllocKey,
            BatchAllocationPlan plan,
            Instant now,
            long nowMillis) {
        Map<BatchAllocationItem, NewMessageSnapshot> snapshots =
                new LinkedHashMap<>(firstNewItemByAllocKey.size());
        Map<BlockKey, Map<Integer, MessageSlot>> slotsByBlock = new LinkedHashMap<>();
        Map<String, AttachmentPending> attachmentsById = new LinkedHashMap<>();
        List<MappingPending> mappingsToWrite = new ArrayList<>(firstNewItemByAllocKey.size());

        for (Map.Entry<BatchAllocationItem, PreparedItem> entry : firstNewItemByAllocKey.entrySet()) {
            BatchAllocationItem allocKey = entry.getKey();
            PreparedItem item = entry.getValue();
            HistoryCommitInput input = item.input();
            Message message = input.message();
            long seq = plan.assignedSeqByItem().get(allocKey);
            String serverMsgId = resolveServerMsgId(input.conversationId(), message);
            long sendTime = safeSendTime(message, nowMillis);
            long createTime = message.getCreateTime() != null && message.getCreateTime() > 0L
                    ? message.getCreateTime()
                    : nowMillis;
            MessageSlot slot = buildSlot(
                    message,
                    serverMsgId,
                    seq,
                    sendTime,
                    createTime,
                    input.candidateMembershipVersion());
            snapshots.put(allocKey, new NewMessageSnapshot(serverMsgId, seq, sendTime, slot));

            BlockKey blockKey = new BlockKey(input.conversationId(), BlockIndexUtil.blockNo(seq));
            slotsByBlock.computeIfAbsent(blockKey, ignored -> new LinkedHashMap<>())
                    .putIfAbsent(BlockIndexUtil.index(seq), slot);

            if (item.attachmentId() != null) {
                attachmentsById.putIfAbsent(item.attachmentId(), new AttachmentPending(
                        item.attachmentId(),
                        input.conversationId(),
                        serverMsgId,
                        message.getClientMsgId(),
                        seq,
                        message.getSenderId(),
                        message.getContentType().getCode(),
                        sendTime));
            }
            mappingsToWrite.add(new MappingPending(
                    item.mappingId(),
                    input.conversationId(),
                    message.getClientMsgId(),
                    serverMsgId,
                    seq,
                    message.getSenderId(),
                    sendTime,
                    input.payloadFingerprint()));
        }

        // 1. 按会话升序批量更新 conversation_sequence.maxSeq。
        BulkOperations seqBulk = mongoTemplate.bulkOps(
                BulkOperations.BulkMode.ORDERED, ConversationSequenceDoc.class);
        boolean hasSeqUpdates = false;
        for (String conversationId : sortedConversationIds) {
            Long newMaxSeq = plan.newMaxSeqByConversation().get(conversationId);
            if (newMaxSeq == null) {
                continue;
            }
            seqBulk.updateOne(
                    Query.query(Criteria.where("_id").is(conversationId)),
                    new Update()
                            .set("maxSeq", newMaxSeq)
                            .inc("lockVersion", 1L));
            hasSeqUpdates = true;
        }
        if (hasSeqUpdates) {
            seqBulk.execute();
        }

        // 2. 批量写入 message_block 槽位（支持跨块写入，块内按 slotIndex 去重）。
        BulkOperations blockBulk = mongoTemplate.bulkOps(
                BulkOperations.BulkMode.UNORDERED, MessageBlockDoc.class);
        for (Map.Entry<BlockKey, Map<Integer, MessageSlot>> blockEntry : slotsByBlock.entrySet()) {
            String conversationId = blockEntry.getKey().conversationId();
            long blockNo = blockEntry.getKey().blockNo();
            long start = blockNo * BlockIndexUtil.BLOCK_SIZE + 1L;
            Update update = new Update()
                    .setOnInsert("_id", conversationId + ":" + blockNo)
                    .setOnInsert("conversationId", conversationId)
                    .setOnInsert("blockNo", blockNo)
                    .setOnInsert("createdAt", now)
                    .setOnInsert("startSeq", start)
                    .setOnInsert("endSeq", start + BlockIndexUtil.BLOCK_SIZE - 1L)
                    .set("updatedAt", now);
            blockEntry.getValue().forEach((slotIndex, slot) -> update.set("messages." + slotIndex, slot));
            blockBulk.upsert(Query.query(Criteria.where("_id")
                    .is(conversationId + ":" + blockNo)
                    .and("conversationId").is(conversationId)), update);
        }
        blockBulk.execute();

        // 3. 批量写入 attachment_metadata（如有附件）。
        if (!attachmentsById.isEmpty()) {
            BulkOperations attachmentBulk = mongoTemplate.bulkOps(
                    BulkOperations.BulkMode.UNORDERED, AttachmentMetadataDoc.class);
            for (AttachmentPending att : attachmentsById.values()) {
                attachmentBulk.upsert(
                        Query.query(Criteria.where("_id").is(att.attachmentId())),
                        new Update()
                                .setOnInsert("createdAt", now)
                                .setOnInsert("conversationId", att.conversationId())
                                .setOnInsert("serverMsgId", att.serverMsgId())
                                .setOnInsert("clientMsgId", att.clientMsgId())
                                .setOnInsert("seq", att.seq())
                                .setOnInsert("senderId", att.senderId())
                                .setOnInsert("contentType", att.contentType())
                                .setOnInsert("sendTime", att.sendTime()));
            }
            attachmentBulk.execute();
        }

        // 4. 批量写入 message_id_mapping（携带规范载荷指纹）。
        BulkOperations mappingBulk = mongoTemplate.bulkOps(
                BulkOperations.BulkMode.UNORDERED, MessageIdMappingDoc.class);
        for (MappingPending mapping : mappingsToWrite) {
            mappingBulk.upsert(
                    Query.query(Criteria.where("_id").is(mapping.mappingId())
                            .and("conversationId").is(mapping.conversationId())),
                    new Update()
                            .setOnInsert("createdAt", now)
                            .setOnInsert("conversationId", mapping.conversationId())
                            .setOnInsert("clientMsgId", mapping.clientMsgId())
                            .setOnInsert("serverMsgId", mapping.serverMsgId())
                            .setOnInsert("seq", mapping.seq())
                            .setOnInsert("senderId", mapping.senderId())
                            .setOnInsert("sendTime", mapping.sendTime())
                            .setOnInsert("payloadFingerprint", mapping.payloadFingerprint()));
        }
        mappingBulk.execute();

        return snapshots;
    }

    private boolean isProvablyRetentionExpired(MessageIdMapping mapping, long nowMillis) {
        if (historyRetentionMillis <= 0L) {
            return false;
        }
        long timestampMillis;
        if (mapping.getCreatedAt() != null) {
            timestampMillis = mapping.getCreatedAt().toEpochMilli();
        } else if (mapping.getSendTime() != null && mapping.getSendTime() > 0L) {
            timestampMillis = mapping.getSendTime();
        } else {
            return false;
        }
        return nowMillis - timestampMillis >= historyRetentionMillis;
    }

    private static String resolveServerMsgId(String conversationId, Message message) {
        if (message.getServerMsgId() != null && !message.getServerMsgId().isBlank()) {
            return message.getServerMsgId();
        }
        return MessageSendFingerprint.deterministicServerMsgId(
                message.getSenderId(),
                conversationId,
                message.getClientMsgId());
    }

    private static long safeSendTime(Message message, long fallbackNowMillis) {
        return message.getSendTime() != null && message.getSendTime() > 0L
                ? message.getSendTime()
                : fallbackNowMillis;
    }

    private static String resolvePersistedFingerprint(String storedFingerprint, String incomingFingerprint) {
        return (storedFingerprint != null && !storedFingerprint.isBlank())
                ? storedFingerprint
                : incomingFingerprint;
    }

    static boolean isRetryableTransactionError(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor != null) {
            if (cursor instanceof MongoException mongoException
                    && (mongoException.getCode() == WRITE_CONFLICT_ERROR_CODE
                    || mongoException.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)
                    || mongoException.hasErrorLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL))) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static void sleepRetryBackoff(int attempt) {
        long base = BASE_RETRY_BACKOFF_MS << Math.min(attempt - 1, 3);
        long jitter = ThreadLocalRandom.current().nextLong(base / 2L + 1L);
        try {
            Thread.sleep(base + jitter);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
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

    private record BlockKey(String conversationId, long blockNo) {
    }

    private record PreparedBatch(
            List<PreparedItem> items,
            List<String> sortedConversationIds) {
    }

    private record PreparedItem(
            HistoryCommitInput input,
            ClientMessageIdentity identity,
            String mappingId,
            String attachmentId) {
    }

    private record NewMessageSnapshot(
            String serverMsgId,
            long seq,
            long sendTime,
            MessageSlot slot) {
    }

    private record AttachmentPending(
            String attachmentId,
            String conversationId,
            String serverMsgId,
            String clientMsgId,
            long seq,
            String senderId,
            Integer contentType,
            long sendTime) {
    }

    private record MappingPending(
            String mappingId,
            String conversationId,
            String clientMsgId,
            String serverMsgId,
            long seq,
            String senderId,
            long sendTime,
            String payloadFingerprint) {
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
        return toModel(byId);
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
                Query.query(Criteria.where("_id").in(blockIds)
                        .and("conversationId").in(seqsByConv.keySet())),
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
                        result.put(
                                new ConversationSeqKey(block.getConversationId(), slot.getSeq()),
                                normalizeSlot(slot));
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
        model.setPayloadFingerprint(document.getPayloadFingerprint());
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

    /** Mongo 在 Object 字段上可能返回 BSON Binary；端口边界统一规范为防御性拷贝的 byte[]。 */
    private MessageSlot normalizeSlot(MessageSlot slot) {
        if (slot != null) {
            if (slot.getContent() instanceof Binary binary) {
                byte[] data = binary.getData();
                slot.setContent(data == null ? null : data.clone());
            } else if (slot.getContent() instanceof byte[] bytes) {
                slot.setContent(bytes.clone());
            }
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

    private MessageSlot buildSlot(
            Message message,
            String serverMsgId,
            long seq,
            long sendTime,
            long createTime,
            long membershipVersion) {
        MessageSlot slot = new MessageSlot();
        slot.setSeq(seq);
        slot.setClientMsgId(message.getClientMsgId());
        slot.setServerMsgId(serverMsgId);
        slot.setSenderId(message.getSenderId());
        slot.setSenderName(message.getSenderNickName());
        slot.setReceiverId(message.getReceiverId());
        slot.setGroupId(message.getGroupId());
        slot.setSessionType(message.getChatType() == null ? null : message.getChatType().getCode());
        slot.setContentType(message.getContentType() == null ? null : message.getContentType().getCode());
        slot.setContent(MessageSlotSnapshotSupport.copyContentBytes(message.getContent()));
        slot.setSendTime(sendTime);
        slot.setCreateTime(createTime);
        slot.setStatus(message.getStatus() == null
                ? MessageStatus.ACCEPTED.getCode()
                : message.getStatus().getCode());
        slot.setPlatformType(message.getPlatformType() == null ? null : message.getPlatformType().getCode());
        slot.setUniqueId(message.getUniqueId());
        slot.setSource(message.getSource() == null ? null : message.getSource().getCode());
        slot.setMembershipVersion(Math.max(0L, membershipVersion));
        slot.setOptions(MessageSlotSnapshotSupport.copyOptionsOrDefault(message.getOptions()));
        slot.setAttributes(MessageSlotSnapshotSupport.copyAttributes(message.getAttributes()));
        return slot;
    }
}
