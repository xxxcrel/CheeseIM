package com.cheeseocean.im.storage.jdbc.history;

import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.MessageMutationTypeEnum;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.AttachmentMetadata;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.storage.jdbc.business.JdbcSqlSupport;
import com.cheeseocean.im.storage.jdbc.business.JooqSupport;
import com.cheeseocean.im.storage.jdbc.jooq.tables.ImMessageHistory;
import com.cheeseocean.im.storage.jdbc.jooq.tables.ImMessageMutation;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImAttachmentMetadataRecord;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImMessageHistoryRecord;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImMessageIdMappingRecord;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImMessageMutationRecord;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jooq.BatchBindStep;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Query;
import org.jooq.Record3;
import org.jooq.Row2;
import org.jooq.Row3;
import org.jooq.impl.DSL;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.cheeseocean.im.storage.jdbc.jooq.tables.ImAttachmentMetadata.IM_ATTACHMENT_METADATA;
import static com.cheeseocean.im.storage.jdbc.jooq.tables.ImMessageHistory.IM_MESSAGE_HISTORY;
import static com.cheeseocean.im.storage.jdbc.jooq.tables.ImMessageIdMapping.IM_MESSAGE_ID_MAPPING;
import static com.cheeseocean.im.storage.jdbc.jooq.tables.ImMessageMutation.IM_MESSAGE_MUTATION;

/**
 * 关系型消息历史共享实现（基于 jOOQ 类型安全 DSL，PostgreSQL / MySQL 共用）。
 *
 * <p>设计要点：
 * <ul>
 *   <li>JSON 序列化在开启数据库事务前完成，空选项/空属性存 {@code NULL}，避免持锁期间序列化与读路径多余反序列化；</li>
 *   <li>历史表、附件表与映射表各自按主键升序排列并分块批写，消除跨表锁序反转与大包超限；</li>
 *   <li>同时校验 {@code (conversation_id, seq)} 与 {@code (conversation_id, sender_id, client_msg_id)} 冲突，
 *       任一冲突不匹配均回滚整批，彻底消除静默裂脑；</li>
 *   <li>{@code created_at} 统一采用 UTC 毫秒 {@code BIGINT}，规避 MySQL {@code TIMESTAMP(6)} 2038 与时区偏移问题。</li>
 * </ul></p>
 *
 * @author xxxcrel
 */
public class JdbcMessageHistoryRepository implements MessageHistoryRepository {

    public static final int MAX_PAGE_LIMIT = 500;
    private static final int HISTORY_WRITE_CHUNK_SIZE = 100;
    private static final String REVOKED_SUFFIX = ":REVOKED";
    private static final TypeReference<Map<String, String>> STRING_MAP_TYPE = new TypeReference<>() {
    };

    private final DSLContext dsl;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final Query insertAttachmentIgnoreTemplate;

    public JdbcMessageHistoryRepository(
            DSLContext dsl,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.insertAttachmentIgnoreTemplate = JooqSupport.insertIgnore(
                dsl,
                dsl.insertInto(
                                IM_ATTACHMENT_METADATA,
                                IM_ATTACHMENT_METADATA.ATTACHMENT_ID,
                                IM_ATTACHMENT_METADATA.CONVERSATION_ID,
                                IM_ATTACHMENT_METADATA.SERVER_MSG_ID,
                                IM_ATTACHMENT_METADATA.CLIENT_MSG_ID,
                                IM_ATTACHMENT_METADATA.SEQ,
                                IM_ATTACHMENT_METADATA.SENDER_ID,
                                IM_ATTACHMENT_METADATA.CONTENT_TYPE,
                                IM_ATTACHMENT_METADATA.SEND_TIME,
                                IM_ATTACHMENT_METADATA.CREATED_AT)
                        .values(
                                (String) null, (String) null, (String) null, (String) null,
                                (Long) null, (String) null, (Integer) null, (Long) null, (Long) null),
                IM_ATTACHMENT_METADATA.ATTACHMENT_ID);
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
        List<PendingMessage> pending = new ArrayList<>();
        for (HistoryEvent event : events) {
            if (event == null) {
                continue;
            }
            List<Message> messages = event.getMessages();
            if (messages == null || messages.isEmpty()) {
                continue;
            }
            String conversationId = event.getConversationId();
            if (JdbcSqlSupport.isBlank(conversationId)) {
                throw new IllegalArgumentException("HistoryEvent requires conversationId");
            }
            for (Message message : messages) {
                if (message == null) {
                    continue;
                }
                if (message.getSeq() == null || message.getSeq() <= 0L) {
                    throw new IllegalArgumentException("Message requires positive seq: conversationId=" + conversationId);
                }
                if (JdbcSqlSupport.isBlank(message.getServerMsgId())) {
                    throw new IllegalArgumentException("Message requires non-blank serverMsgId: conversationId=" + conversationId);
                }
                // 校验三元组非空并提前在事务外完成 JSON 序列化，缩短数据库锁持有时间。
                String mappingId = mappingId(conversationId, message.getSenderId(), message.getClientMsgId());
                String attachmentId = (message.getContentType() != null && message.getContentType().hasAttachment())
                        ? extractAttachmentId(conversationId, message.getSeq(), message.getContent())
                        : null;
                String optionsJson = serializeOptions(message.getOptions());
                String attributesJson = serializeAttributes(message.getAttributes());
                pending.add(new PendingMessage(
                        conversationId,
                        mappingId,
                        attachmentId,
                        optionsJson,
                        attributesJson,
                        message));
            }
        }
        if (pending.isEmpty()) {
            return;
        }

        List<PendingMessage> historySorted = new ArrayList<>(pending);
        historySorted.sort(Comparator.comparing(PendingMessage::conversationId)
                .thenComparingLong(entry -> entry.message().getSeq()));

        List<PendingMessage> attachmentsSorted = pending.stream()
                .filter(entry -> entry.attachmentId() != null)
                .sorted(Comparator.comparing(PendingMessage::attachmentId))
                .toList();

        List<PendingMessage> mappingsSorted = new ArrayList<>(pending);
        mappingsSorted.sort(Comparator.comparing(PendingMessage::conversationId)
                .thenComparing(entry -> entry.message().getSenderId())
                .thenComparing(entry -> entry.message().getClientMsgId()));

        long nowMillis = System.currentTimeMillis();

        JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.executeWithoutResult(status -> {
                    for (List<PendingMessage> chunk : JdbcSqlSupport.chunked(historySorted, HISTORY_WRITE_CHUNK_SIZE)) {
                        int inserted = insertHistoryBatch(chunk, nowMillis);
                        if (inserted != chunk.size()) {
                            verifyHistoryConflicts(chunk);
                        }
                    }
                    if (!attachmentsSorted.isEmpty()) {
                        for (List<PendingMessage> chunk : JdbcSqlSupport.chunked(
                                attachmentsSorted, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
                            insertAttachmentBatch(chunk, nowMillis);
                        }
                    }
                    for (List<PendingMessage> chunk : JdbcSqlSupport.chunked(
                            mappingsSorted, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
                        int inserted = insertMappingBatch(chunk, nowMillis);
                        if (inserted != chunk.size()) {
                            verifyMappingConflicts(chunk);
                        }
                    }
                }));
    }

    /**
     * 使用单条多行 {@code INSERT ... VALUES (...), (...)} 写入分块历史，直接获取精确插入行数：
     * 正常无冲突批 {@code inserted == pending.size()} 时彻底跳过回表校验，消除 {@code reWriteBatchedInserts=true}
     * 返回 {@code SUCCESS_NO_INFO} 引发的 100% 全批回查与 32 分区扫描。
     */
    private int insertHistoryBatch(List<PendingMessage> pending, long nowMillis) {
        var insertStep = dsl.insertInto(
                IM_MESSAGE_HISTORY,
                IM_MESSAGE_HISTORY.CONVERSATION_ID,
                IM_MESSAGE_HISTORY.SEQ,
                IM_MESSAGE_HISTORY.CLIENT_MSG_ID,
                IM_MESSAGE_HISTORY.SERVER_MSG_ID,
                IM_MESSAGE_HISTORY.SENDER_ID,
                IM_MESSAGE_HISTORY.SENDER_NAME,
                IM_MESSAGE_HISTORY.RECEIVER_ID,
                IM_MESSAGE_HISTORY.GROUP_ID,
                IM_MESSAGE_HISTORY.SESSION_TYPE,
                IM_MESSAGE_HISTORY.CONTENT_TYPE,
                IM_MESSAGE_HISTORY.CONTENT,
                IM_MESSAGE_HISTORY.SEND_TIME,
                IM_MESSAGE_HISTORY.CREATE_TIME,
                IM_MESSAGE_HISTORY.STATUS,
                IM_MESSAGE_HISTORY.PLATFORM_TYPE,
                IM_MESSAGE_HISTORY.UNIQUE_ID,
                IM_MESSAGE_HISTORY.SOURCE,
                IM_MESSAGE_HISTORY.NEED_UNREAD_COUNT,
                IM_MESSAGE_HISTORY.MEMBERSHIP_VERSION,
                IM_MESSAGE_HISTORY.OPTIONS_JSON,
                IM_MESSAGE_HISTORY.ATTRIBUTES_JSON,
                IM_MESSAGE_HISTORY.CREATED_AT);
        for (PendingMessage entry : pending) {
            Message message = entry.message();
            boolean needUnread = message.getOptions() == null
                    || !Boolean.FALSE.equals(message.getOptions().getNeedUnreadCount());
            insertStep = insertStep.values(
                    entry.conversationId(),
                    message.getSeq(),
                    message.getClientMsgId(),
                    message.getServerMsgId(),
                    message.getSenderId(),
                    message.getSenderNickName(),
                    message.getReceiverId(),
                    message.getGroupId(),
                    message.getChatType() == null ? null : message.getChatType().getCode(),
                    message.getContentType() == null ? null : message.getContentType().getCode(),
                    message.getContent(),
                    message.getSendTime(),
                    message.getCreateTime(),
                    message.getStatus() == null ? null : message.getStatus().getCode(),
                    message.getPlatformType() == null ? null : message.getPlatformType().getCode(),
                    message.getUniqueId(),
                    message.getSource() == null ? null : message.getSource().getCode(),
                    needUnread,
                    Math.max(0L, message.getMembershipVersion()),
                    entry.optionsJson(),
                    entry.attributesJson(),
                    nowMillis);
        }
        return JooqSupport.insertIgnore(dsl, insertStep, IM_MESSAGE_HISTORY.CONVERSATION_ID).execute();
    }

    private void verifyHistoryConflicts(List<PendingMessage> suspects) {
        if (suspects.isEmpty()) {
            return;
        }
        Map<String, String> storedServerMsgIds = new HashMap<>(suspects.size());
        for (List<PendingMessage> chunk : JdbcSqlSupport.chunked(suspects, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            List<Row2<String, Long>> tupleKeys = new ArrayList<>(chunk.size());
            for (PendingMessage entry : chunk) {
                tupleKeys.add(DSL.row(entry.conversationId(), entry.message().getSeq()));
            }
            List<Record3<String, Long, String>> rows = dsl.select(
                            IM_MESSAGE_HISTORY.CONVERSATION_ID,
                            IM_MESSAGE_HISTORY.SEQ,
                            IM_MESSAGE_HISTORY.SERVER_MSG_ID)
                    .from(IM_MESSAGE_HISTORY)
                    .where(DSL.row(IM_MESSAGE_HISTORY.CONVERSATION_ID, IM_MESSAGE_HISTORY.SEQ).in(tupleKeys))
                    .fetch();
            for (Record3<String, Long, String> row : rows) {
                storedServerMsgIds.put(row.value1() + '\0' + row.value2(), row.value3());
            }
        }
        for (PendingMessage entry : suspects) {
            String key = entry.conversationId() + '\0' + entry.message().getSeq();
            String storedServerMsgId = storedServerMsgIds.get(key);
            if (!Objects.equals(storedServerMsgId, entry.message().getServerMsgId())) {
                throw new HistoryIdentityConflictException(
                        "Conflicting im_message_history identity for conversationId=" + entry.conversationId()
                                + ", seq=" + entry.message().getSeq());
            }
        }
    }

    private void insertAttachmentBatch(List<PendingMessage> attachments, long nowMillis) {
        BatchBindStep batch = dsl.batch(insertAttachmentIgnoreTemplate);
        for (PendingMessage entry : attachments) {
            Message message = entry.message();
            batch.bind(
                    entry.attachmentId(),
                    entry.conversationId(),
                    message.getServerMsgId(),
                    message.getClientMsgId(),
                    message.getSeq(),
                    message.getSenderId(),
                    message.getContentType() == null ? null : message.getContentType().getCode(),
                    message.getSendTime(),
                    nowMillis);
        }
        batch.execute();
    }

    private int insertMappingBatch(List<PendingMessage> pending, long nowMillis) {
        var insertStep = dsl.insertInto(
                IM_MESSAGE_ID_MAPPING,
                IM_MESSAGE_ID_MAPPING.CONVERSATION_ID,
                IM_MESSAGE_ID_MAPPING.SENDER_ID,
                IM_MESSAGE_ID_MAPPING.CLIENT_MSG_ID,
                IM_MESSAGE_ID_MAPPING.SERVER_MSG_ID,
                IM_MESSAGE_ID_MAPPING.SEQ,
                IM_MESSAGE_ID_MAPPING.SEND_TIME,
                IM_MESSAGE_ID_MAPPING.CREATED_AT);
        for (PendingMessage entry : pending) {
            Message message = entry.message();
            insertStep = insertStep.values(
                    entry.conversationId(),
                    message.getSenderId(),
                    message.getClientMsgId(),
                    message.getServerMsgId(),
                    message.getSeq(),
                    message.getSendTime(),
                    nowMillis);
        }
        return JooqSupport.insertIgnore(dsl, insertStep, IM_MESSAGE_ID_MAPPING.CONVERSATION_ID).execute();
    }

    private void verifyMappingConflicts(List<PendingMessage> suspects) {
        if (suspects.isEmpty()) {
            return;
        }
        Map<String, MessageIdMapping> storedById = new HashMap<>(suspects.size());
        for (List<PendingMessage> chunk : JdbcSqlSupport.chunked(suspects, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            List<Row3<String, String, String>> tupleKeys = new ArrayList<>(chunk.size());
            for (PendingMessage entry : chunk) {
                tupleKeys.add(DSL.row(
                        entry.conversationId(),
                        entry.message().getSenderId(),
                        entry.message().getClientMsgId()));
            }
            List<MessageIdMapping> rows = dsl.selectFrom(IM_MESSAGE_ID_MAPPING)
                    .where(DSL.row(
                            IM_MESSAGE_ID_MAPPING.CONVERSATION_ID,
                            IM_MESSAGE_ID_MAPPING.SENDER_ID,
                            IM_MESSAGE_ID_MAPPING.CLIENT_MSG_ID).in(tupleKeys))
                    .fetch(JdbcMessageHistoryRepository::mapMapping);
            for (MessageIdMapping row : rows) {
                if (row != null && row.getId() != null) {
                    storedById.putIfAbsent(row.getId(), row);
                }
            }
        }
        for (PendingMessage entry : suspects) {
            Message incoming = entry.message();
            MessageIdMapping stored = storedById.get(entry.mappingId());
            if (stored == null
                    || !Objects.equals(stored.getServerMsgId(), incoming.getServerMsgId())
                    || !Objects.equals(stored.getSeq(), incoming.getSeq())) {
                throw new HistoryIdentityConflictException(
                        "Conflicting message_id_mapping identity for mappingId=" + entry.mappingId());
            }
        }
    }

    public static String mappingId(String conversationId, String senderId, String clientMsgId) {
        if (JdbcSqlSupport.isBlank(conversationId)
                || JdbcSqlSupport.isBlank(senderId)
                || JdbcSqlSupport.isBlank(clientMsgId)) {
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
        if (JdbcSqlSupport.isBlank(conversationId) || limit <= 0) {
            return List.of();
        }
        if (visibleVersionRanges != null && visibleVersionRanges.isEmpty()) {
            return List.of();
        }
        int effectiveLimit = Math.min(limit, MAX_PAGE_LIMIT);
        Condition condition = IM_MESSAGE_HISTORY.CONVERSATION_ID.eq(conversationId);
        if (minSeq > 0L) {
            condition = condition.and(IM_MESSAGE_HISTORY.SEQ.gt(minSeq));
        }
        condition = condition.and(buildVersionCondition(IM_MESSAGE_HISTORY.MEMBERSHIP_VERSION, visibleVersionRanges));
        return dsl.selectFrom(IM_MESSAGE_HISTORY)
                .where(condition)
                .orderBy(IM_MESSAGE_HISTORY.SEQ.desc())
                .limit(effectiveLimit)
                .fetch(this::mapSlot);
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
        if (JdbcSqlSupport.isBlank(conversationId)
                || beginSeq <= 0L || endSeq <= 0L || endSeq < beginSeq || limit <= 0) {
            return new MessageRangeSlice(List.of(), Math.max(0L, beginSeq - 1L), true, 0);
        }
        if (visibleVersionRanges != null && visibleVersionRanges.isEmpty()) {
            return new MessageRangeSlice(List.of(), endSeq, true, 0);
        }
        int effectiveLimit = Math.min(limit, MAX_PAGE_LIMIT);
        int probeLimit = effectiveLimit + 1;
        Condition condition = IM_MESSAGE_HISTORY.CONVERSATION_ID.eq(conversationId)
                .and(IM_MESSAGE_HISTORY.SEQ.ge(beginSeq))
                .and(IM_MESSAGE_HISTORY.SEQ.le(endSeq))
                .and(buildVersionCondition(IM_MESSAGE_HISTORY.MEMBERSHIP_VERSION, visibleVersionRanges));
        List<MessageSlot> rows = dsl.selectFrom(IM_MESSAGE_HISTORY)
                .where(condition)
                .orderBy(IM_MESSAGE_HISTORY.SEQ.asc())
                .limit(probeLimit)
                .fetch(this::mapSlot);
        if (rows.size() > effectiveLimit) {
            List<MessageSlot> page = new ArrayList<>(rows.subList(0, effectiveLimit));
            long coveredEndSeq = page.get(page.size() - 1).getSeq();
            return new MessageRangeSlice(page, coveredEndSeq, false, 1);
        }
        return new MessageRangeSlice(rows, endSeq, true, rows.isEmpty() ? 0 : 1);
    }

    @Override
    public MessageSlot findSlot(String conversationId, long seq) {
        if (JdbcSqlSupport.isBlank(conversationId) || seq <= 0L) {
            return null;
        }
        return dsl.selectFrom(IM_MESSAGE_HISTORY)
                .where(IM_MESSAGE_HISTORY.CONVERSATION_ID.eq(conversationId))
                .and(IM_MESSAGE_HISTORY.SEQ.eq(seq))
                .fetchOne(this::mapSlot);
    }

    @Override
    public AttachmentMetadata findAttachmentMetadata(String attachmentId) {
        if (JdbcSqlSupport.isBlank(attachmentId)) {
            return null;
        }
        return dsl.selectFrom(IM_ATTACHMENT_METADATA)
                .where(IM_ATTACHMENT_METADATA.ATTACHMENT_ID.eq(attachmentId))
                .fetchOne(JdbcMessageHistoryRepository::mapAttachment);
    }

    @Override
    public Map<String, AttachmentMetadata> findAttachmentMetadataBatch(Collection<String> attachmentIds) {
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return Map.of();
        }
        List<String> valid = attachmentIds.stream()
                .filter(id -> !JdbcSqlSupport.isBlank(id))
                .distinct()
                .toList();
        if (valid.isEmpty()) {
            return Map.of();
        }
        Map<String, AttachmentMetadata> result = new LinkedHashMap<>(valid.size());
        for (AttachmentMetadata mapped : dsl.selectFrom(IM_ATTACHMENT_METADATA)
                .where(IM_ATTACHMENT_METADATA.ATTACHMENT_ID.in(valid))
                .fetch(JdbcMessageHistoryRepository::mapAttachment)) {
            if (mapped.getId() != null) {
                result.put(mapped.getId(), mapped);
            }
        }
        return result;
    }

    @Override
    public List<MessageMutation> findRevokedMutations(List<String> serverMsgIds) {
        if (serverMsgIds == null || serverMsgIds.isEmpty()) {
            return List.of();
        }
        Set<String> mutationIds = new LinkedHashSet<>();
        for (String id : serverMsgIds) {
            if (!JdbcSqlSupport.isBlank(id)) {
                mutationIds.add(id + REVOKED_SUFFIX);
            }
        }
        if (mutationIds.isEmpty()) {
            return List.of();
        }
        List<MessageMutation> results = new ArrayList<>(mutationIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(mutationIds)) {
            results.addAll(dsl.selectFrom(IM_MESSAGE_MUTATION)
                    .where(IM_MESSAGE_MUTATION.MUTATION_ID.in(chunk))
                    .fetch(JdbcMessageHistoryRepository::mapMutation));
        }
        return results;
    }

    @Override
    public MessageIdMapping findMappingByServerMessageId(String serverMsgId) {
        if (JdbcSqlSupport.isBlank(serverMsgId)) {
            return null;
        }
        return dsl.selectFrom(IM_MESSAGE_ID_MAPPING)
                .where(IM_MESSAGE_ID_MAPPING.SERVER_MSG_ID.eq(serverMsgId))
                .limit(1)
                .fetchOne(JdbcMessageHistoryRepository::mapMapping);
    }

    @Override
    public MessageIdMapping findMappingByClientMessageId(
            String conversationId,
            String senderId,
            String clientMsgId) {
        if (JdbcSqlSupport.isBlank(conversationId)
                || JdbcSqlSupport.isBlank(senderId)
                || JdbcSqlSupport.isBlank(clientMsgId)) {
            return null;
        }
        return dsl.selectFrom(IM_MESSAGE_ID_MAPPING)
                .where(IM_MESSAGE_ID_MAPPING.CONVERSATION_ID.eq(conversationId))
                .and(IM_MESSAGE_ID_MAPPING.SENDER_ID.eq(senderId))
                .and(IM_MESSAGE_ID_MAPPING.CLIENT_MSG_ID.eq(clientMsgId))
                .fetchOne(JdbcMessageHistoryRepository::mapMapping);
    }

    @Override
    public Map<ClientMessageIdentity, MessageIdMapping> findMappingsByClientIdentities(
            Collection<ClientMessageIdentity> identities) {
        if (identities == null || identities.isEmpty()) {
            return Map.of();
        }
        List<ClientMessageIdentity> valid = new ArrayList<>(identities.size());
        Set<ClientMessageIdentity> seen = new LinkedHashSet<>(identities.size());
        for (ClientMessageIdentity id : identities) {
            if (id == null || JdbcSqlSupport.isBlank(id.conversationId())
                    || JdbcSqlSupport.isBlank(id.senderId())
                    || JdbcSqlSupport.isBlank(id.clientMsgId())) {
                continue;
            }
            if (seen.add(id)) {
                valid.add(id);
            }
        }
        if (valid.isEmpty()) {
            return Map.of();
        }
        Map<ClientMessageIdentity, MessageIdMapping> result = new LinkedHashMap<>(valid.size());
        for (List<ClientMessageIdentity> chunk : JdbcSqlSupport.chunked(valid)) {
            List<Row3<String, String, String>> tupleKeys = new ArrayList<>(chunk.size());
            for (ClientMessageIdentity id : chunk) {
                tupleKeys.add(DSL.row(id.conversationId(), id.senderId(), id.clientMsgId()));
            }
            List<MessageIdMapping> rows = dsl.selectFrom(IM_MESSAGE_ID_MAPPING)
                    .where(DSL.row(
                            IM_MESSAGE_ID_MAPPING.CONVERSATION_ID,
                            IM_MESSAGE_ID_MAPPING.SENDER_ID,
                            IM_MESSAGE_ID_MAPPING.CLIENT_MSG_ID).in(tupleKeys))
                    .fetch(JdbcMessageHistoryRepository::mapMapping);
            for (MessageIdMapping row : rows) {
                if (row != null && row.getConversationId() != null
                        && row.getSenderId() != null && row.getClientMsgId() != null) {
                    result.putIfAbsent(
                            new ClientMessageIdentity(
                                    row.getConversationId(), row.getSenderId(), row.getClientMsgId()),
                            row);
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
        List<ConversationSeqKey> valid = new ArrayList<>(keys.size());
        Set<ConversationSeqKey> seen = new LinkedHashSet<>(keys.size());
        for (ConversationSeqKey key : keys) {
            if (key == null || JdbcSqlSupport.isBlank(key.conversationId()) || key.seq() <= 0L) {
                continue;
            }
            if (seen.add(key)) {
                valid.add(key);
            }
        }
        if (valid.isEmpty()) {
            return Map.of();
        }
        Map<ConversationSeqKey, MessageSlot> result = new LinkedHashMap<>(valid.size());
        for (List<ConversationSeqKey> chunk : JdbcSqlSupport.chunked(valid)) {
            List<Row2<String, Long>> tupleKeys = new ArrayList<>(chunk.size());
            for (ConversationSeqKey key : chunk) {
                tupleKeys.add(DSL.row(key.conversationId(), key.seq()));
            }
            dsl.selectFrom(IM_MESSAGE_HISTORY)
                    .where(DSL.row(IM_MESSAGE_HISTORY.CONVERSATION_ID, IM_MESSAGE_HISTORY.SEQ).in(tupleKeys))
                    .forEach(record -> {
                        if (record != null && record.getConversationId() != null && record.getSeq() != null
                                && record.getSeq() > 0L) {
                            result.putIfAbsent(
                                    new ConversationSeqKey(record.getConversationId(), record.getSeq()),
                                    mapSlot(record));
                        }
                    });
        }
        return result;
    }

    @Override
    public Map<String, MessageIdMapping> findMappingsByServerMessageIds(Collection<String> serverMsgIds) {
        if (serverMsgIds == null || serverMsgIds.isEmpty()) {
            return Map.of();
        }
        List<String> ids = JdbcSqlSupport.distinctNonBlank(serverMsgIds);
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<String, MessageIdMapping> mappings = new LinkedHashMap<>();
        for (List<String> chunk : JdbcSqlSupport.chunked(ids)) {
            List<MessageIdMapping> rows = dsl.selectFrom(IM_MESSAGE_ID_MAPPING)
                    .where(IM_MESSAGE_ID_MAPPING.SERVER_MSG_ID.in(chunk))
                    .fetch(JdbcMessageHistoryRepository::mapMapping);
            for (MessageIdMapping row : rows) {
                if (row != null && row.getServerMsgId() != null) {
                    mappings.putIfAbsent(row.getServerMsgId(), row);
                }
            }
        }
        return mappings;
    }

    @Override
    public Set<Long> findExistingSeqs(String conversationId, Collection<Long> seqs) {
        if (JdbcSqlSupport.isBlank(conversationId) || seqs == null || seqs.isEmpty()) {
            return Set.of();
        }
        Set<Long> targetSeqs = new LinkedHashSet<>();
        for (Long seq : seqs) {
            if (seq != null && seq > 0L) {
                targetSeqs.add(seq);
            }
        }
        if (targetSeqs.isEmpty()) {
            return Set.of();
        }
        Set<Long> present = new HashSet<>();
        for (List<Long> chunk : JdbcSqlSupport.chunked(targetSeqs)) {
            present.addAll(dsl.select(IM_MESSAGE_HISTORY.SEQ)
                    .from(IM_MESSAGE_HISTORY)
                    .where(IM_MESSAGE_HISTORY.CONVERSATION_ID.eq(conversationId))
                    .and(IM_MESSAGE_HISTORY.SEQ.in(chunk))
                    .fetch(IM_MESSAGE_HISTORY.SEQ));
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
        if (JdbcSqlSupport.isBlank(conversationId)
                || JdbcSqlSupport.isBlank(readerUserId)
                || upToSeq <= afterSeq) {
            return 0L;
        }
        if (visibleVersionRanges != null && visibleVersionRanges.isEmpty()) {
            return 0L;
        }
        ImMessageHistory m = IM_MESSAGE_HISTORY.as("m");
        ImMessageMutation mu = IM_MESSAGE_MUTATION.as("mu");
        Long count = dsl.selectCount()
                .from(m)
                .leftJoin(mu)
                .on(mu.CONVERSATION_ID.eq(m.CONVERSATION_ID)
                        .and(mu.SERVER_MSG_ID.eq(m.SERVER_MSG_ID))
                        .and(mu.MUTATION_TYPE.eq(MessageMutationTypeEnum.REVOKED.getCode())))
                .where(m.CONVERSATION_ID.eq(conversationId))
                .and(m.SEQ.gt(afterSeq))
                .and(m.SEQ.le(upToSeq))
                .and(m.SENDER_ID.ne(readerUserId))
                .and(DSL.coalesce(m.STATUS, 0).ne(MessageStatus.REVOKED.getCode()))
                .and(m.NEED_UNREAD_COUNT.isTrue())
                .and(mu.MUTATION_ID.isNull())
                .and(buildVersionCondition(m.MEMBERSHIP_VERSION, visibleVersionRanges))
                .fetchOne(0, Long.class);
        return count == null ? 0L : Math.max(0L, count);
    }

    @Override
    public Map<String, Long> countUnreadMessagesBatch(String readerUserId, List<SeqRangeRequest> ranges) {
        if (JdbcSqlSupport.isBlank(readerUserId) || ranges == null || ranges.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> results = new LinkedHashMap<>(ranges.size());
        List<SeqRangeRequest> queryable = new ArrayList<>(ranges.size());
        for (SeqRangeRequest range : ranges) {
            if (range == null || JdbcSqlSupport.isBlank(range.getConversationId())) {
                continue;
            }
            String convId = range.getConversationId();
            results.putIfAbsent(convId, 0L);
            if (range.getEndSeq() <= range.getBeginSeq()) {
                continue;
            }
            if (range.getVisibleVersionRanges() != null && range.getVisibleVersionRanges().isEmpty()) {
                continue;
            }
            queryable.add(range);
        }
        if (queryable.isEmpty()) {
            return results;
        }
        ImMessageHistory m = IM_MESSAGE_HISTORY.as("m");
        ImMessageMutation mu = IM_MESSAGE_MUTATION.as("mu");
        int chunkSize = 25;
        for (int start = 0; start < queryable.size(); start += chunkSize) {
            List<SeqRangeRequest> chunk = queryable.subList(start, Math.min(queryable.size(), start + chunkSize));
            Condition rangeDisjunction = null;
            for (SeqRangeRequest range : chunk) {
                Condition perConv = m.CONVERSATION_ID.eq(range.getConversationId())
                        .and(m.SEQ.gt(range.getBeginSeq()))
                        .and(m.SEQ.le(range.getEndSeq()))
                        .and(buildVersionCondition(m.MEMBERSHIP_VERSION, range.getVisibleVersionRanges()));
                rangeDisjunction = rangeDisjunction == null ? perConv : rangeDisjunction.or(perConv);
            }
            if (rangeDisjunction == null) {
                continue;
            }
            dsl.select(m.CONVERSATION_ID, DSL.count())
                    .from(m)
                    .leftJoin(mu)
                    .on(mu.CONVERSATION_ID.eq(m.CONVERSATION_ID)
                            .and(mu.SERVER_MSG_ID.eq(m.SERVER_MSG_ID))
                            .and(mu.MUTATION_TYPE.eq(MessageMutationTypeEnum.REVOKED.getCode())))
                    .where(rangeDisjunction)
                    .and(m.SENDER_ID.ne(readerUserId))
                    .and(DSL.coalesce(m.STATUS, 0).ne(MessageStatus.REVOKED.getCode()))
                    .and(m.NEED_UNREAD_COUNT.isTrue())
                    .and(mu.MUTATION_ID.isNull())
                    .groupBy(m.CONVERSATION_ID)
                    .fetch()
                    .forEach(row -> {
                        String convId = row.value1();
                        Integer cnt = row.value2();
                        if (convId != null && cnt != null) {
                            results.put(convId, Math.max(0L, cnt.longValue()));
                        }
                    });
        }
        return results;
    }

    @Override
    public long findMaxPersistedSeq(String conversationId, List<MemberVersionRange> visibleVersionRanges) {
        if (JdbcSqlSupport.isBlank(conversationId)) {
            return 0L;
        }
        if (visibleVersionRanges != null && visibleVersionRanges.isEmpty()) {
            return 0L;
        }
        Condition condition = IM_MESSAGE_HISTORY.CONVERSATION_ID.eq(conversationId)
                .and(buildVersionCondition(IM_MESSAGE_HISTORY.MEMBERSHIP_VERSION, visibleVersionRanges));
        Long maxSeq = dsl.select(IM_MESSAGE_HISTORY.SEQ)
                .from(IM_MESSAGE_HISTORY)
                .where(condition)
                .orderBy(IM_MESSAGE_HISTORY.SEQ.desc())
                .limit(1)
                .fetchOne(IM_MESSAGE_HISTORY.SEQ);
        return maxSeq == null ? 0L : Math.max(0L, maxSeq);
    }

    @Override
    public Map<String, Long> findMaxPersistedSeqBatch(List<SeqRangeRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> results = new LinkedHashMap<>(requests.size());
        List<String> unfilteredIds = new ArrayList<>();
        List<SeqRangeRequest> filteredRequests = new ArrayList<>();
        for (SeqRangeRequest request : requests) {
            if (request == null || JdbcSqlSupport.isBlank(request.getConversationId())) {
                continue;
            }
            List<MemberVersionRange> ranges = request.getVisibleVersionRanges();
            if (ranges == null) {
                unfilteredIds.add(request.getConversationId());
            } else if (!ranges.isEmpty()) {
                filteredRequests.add(request);
            }
        }
        if (!unfilteredIds.isEmpty()) {
            for (List<String> chunk : JdbcSqlSupport.chunked(JdbcSqlSupport.distinctNonBlank(unfilteredIds))) {
                dsl.select(IM_MESSAGE_HISTORY.CONVERSATION_ID, DSL.max(IM_MESSAGE_HISTORY.SEQ))
                        .from(IM_MESSAGE_HISTORY)
                        .where(IM_MESSAGE_HISTORY.CONVERSATION_ID.in(chunk))
                        .groupBy(IM_MESSAGE_HISTORY.CONVERSATION_ID)
                        .fetch()
                        .forEach(row -> {
                            Long maxSeq = row.value2();
                            if (maxSeq != null && maxSeq > 0L) {
                                results.put(row.value1(), maxSeq);
                            }
                        });
            }
        }
        for (SeqRangeRequest request : filteredRequests) {
            long maxSeq = findMaxPersistedSeq(request.getConversationId(), request.getVisibleVersionRanges());
            if (maxSeq > 0L) {
                results.put(request.getConversationId(), maxSeq);
            }
        }
        return results;
    }

    private static Condition buildVersionCondition(
            Field<Long> versionField,
            List<MemberVersionRange> visibleVersionRanges) {
        if (visibleVersionRanges == null) {
            return DSL.noCondition();
        }
        if (visibleVersionRanges.isEmpty()) {
            return DSL.falseCondition();
        }
        Condition disjunction = null;
        for (MemberVersionRange range : visibleVersionRanges) {
            if (range == null || range.getJoinedVersion() <= 0L
                    || range.getLeftVersionExclusive() <= range.getJoinedVersion()) {
                continue;
            }
            Condition clause = range.getLeftVersionExclusive() == Long.MAX_VALUE
                    ? versionField.ge(range.getJoinedVersion())
                    : versionField.ge(range.getJoinedVersion())
                            .and(versionField.lt(range.getLeftVersionExclusive()));
            disjunction = disjunction == null ? clause : disjunction.or(clause);
        }
        if (disjunction == null) {
            return DSL.falseCondition();
        }
        return versionField.gt(0L).and(disjunction);
    }

    @Override
    public MessageMutation findMutationById(String mutationId) {
        if (JdbcSqlSupport.isBlank(mutationId)) {
            return null;
        }
        return dsl.selectFrom(IM_MESSAGE_MUTATION)
                .where(IM_MESSAGE_MUTATION.MUTATION_ID.eq(mutationId))
                .fetchOne(JdbcMessageHistoryRepository::mapMutation);
    }

    @Override
    public MessageMutation upsertMutation(MessageMutation mutation) {
        if (mutation == null || JdbcSqlSupport.isBlank(mutation.getId())) {
            throw new IllegalArgumentException("MessageMutation requires non-blank id");
        }
        if (mutation.getMutationType() == null) {
            throw new IllegalArgumentException("MessageMutation requires mutationType");
        }
        long createdAtMillis = mutation.getCreatedAt() == null
                ? System.currentTimeMillis()
                : mutation.getCreatedAt().toEpochMilli();
        JooqSupport.insertIgnore(
                        dsl,
                        dsl.insertInto(
                                        IM_MESSAGE_MUTATION,
                                        IM_MESSAGE_MUTATION.MUTATION_ID,
                                        IM_MESSAGE_MUTATION.SERVER_MSG_ID,
                                        IM_MESSAGE_MUTATION.CONVERSATION_ID,
                                        IM_MESSAGE_MUTATION.MUTATION_TYPE,
                                        IM_MESSAGE_MUTATION.OPERATOR_USER_ID,
                                        IM_MESSAGE_MUTATION.OPERATOR_NAME,
                                        IM_MESSAGE_MUTATION.TARGET_SENDER_ID,
                                        IM_MESSAGE_MUTATION.TARGET_SENDER_NAME,
                                        IM_MESSAGE_MUTATION.REASON,
                                        IM_MESSAGE_MUTATION.MUTATION_VERSION,
                                        IM_MESSAGE_MUTATION.CREATED_AT)
                                .values(
                                        mutation.getId(),
                                        mutation.getServerMsgId(),
                                        mutation.getConversationId(),
                                        mutation.getMutationType(),
                                        mutation.getOperatorUserId(),
                                        mutation.getOperatorName(),
                                        mutation.getTargetSenderId(),
                                        mutation.getTargetSenderName(),
                                        mutation.getReason(),
                                        mutation.getMutationVersion(),
                                        createdAtMillis),
                        IM_MESSAGE_MUTATION.MUTATION_ID)
                .execute();
        return findMutationById(mutation.getId());
    }

    @Override
    public List<MessageMutation> findMutationsAfter(
            String conversationId,
            Instant afterCreatedAt,
            String afterMutationId,
            int limit) {
        if (JdbcSqlSupport.isBlank(conversationId) || afterCreatedAt == null || limit <= 0) {
            return List.of();
        }
        int effectiveLimit = Math.min(limit, MAX_PAGE_LIMIT);
        long cursorMillis = afterCreatedAt.toEpochMilli();
        String cursorId = afterMutationId == null ? "" : afterMutationId;
        // 元组比较直接命中 idx_im_msg_mutation_conv_created (conversation_id, created_at, mutation_id)。
        return dsl.selectFrom(IM_MESSAGE_MUTATION)
                .where(IM_MESSAGE_MUTATION.CONVERSATION_ID.eq(conversationId))
                .and(DSL.row(IM_MESSAGE_MUTATION.CREATED_AT, IM_MESSAGE_MUTATION.MUTATION_ID)
                        .gt(cursorMillis, cursorId))
                .orderBy(IM_MESSAGE_MUTATION.CREATED_AT.asc(), IM_MESSAGE_MUTATION.MUTATION_ID.asc())
                .limit(effectiveLimit)
                .fetch(JdbcMessageHistoryRepository::mapMutation);
    }

    private MessageSlot mapSlot(ImMessageHistoryRecord record) {
        Long seq = record.getSeq();
        String serverMsgId = record.getServerMsgId();
        MessageSlot slot = new MessageSlot();
        slot.setSeq(seq);
        slot.setClientMsgId(record.getClientMsgId());
        slot.setServerMsgId(serverMsgId);
        slot.setSenderId(record.getSenderId());
        slot.setSenderName(record.getSenderName());
        slot.setReceiverId(record.getReceiverId());
        slot.setGroupId(record.getGroupId());
        slot.setSessionType(record.getSessionType());
        slot.setContentType(record.getContentType());
        slot.setContent(record.getContent());
        slot.setSendTime(record.getSendTime());
        slot.setCreateTime(record.getCreateTime());
        slot.setStatus(record.getStatus());
        slot.setPlatformType(record.getPlatformType());
        slot.setUniqueId(record.getUniqueId());
        slot.setSource(record.getSource());
        slot.setMembershipVersion(JooqSupport.longOrZero(record.getMembershipVersion()));
        slot.setOptions(readOptions(record.getOptionsJson(), serverMsgId, seq));
        slot.setAttributes(readAttributes(record.getAttributesJson(), serverMsgId, seq));
        return slot;
    }

    private static MessageIdMapping mapMapping(ImMessageIdMappingRecord record) {
        String conversationId = record.getConversationId();
        String senderId = record.getSenderId();
        String clientMsgId = record.getClientMsgId();
        MessageIdMapping mapping = new MessageIdMapping();
        mapping.setId(mappingId(conversationId, senderId, clientMsgId));
        mapping.setConversationId(conversationId);
        mapping.setClientMsgId(clientMsgId);
        mapping.setServerMsgId(record.getServerMsgId());
        mapping.setSeq(record.getSeq());
        mapping.setSenderId(senderId);
        mapping.setSendTime(record.getSendTime());
        Long createdAtMillis = record.getCreatedAt();
        mapping.setCreatedAt(createdAtMillis == null ? null : Instant.ofEpochMilli(createdAtMillis));
        return mapping;
    }

    private static AttachmentMetadata mapAttachment(ImAttachmentMetadataRecord record) {
        AttachmentMetadata metadata = new AttachmentMetadata();
        metadata.setId(record.getAttachmentId());
        metadata.setConversationId(record.getConversationId());
        metadata.setServerMsgId(record.getServerMsgId());
        metadata.setClientMsgId(record.getClientMsgId());
        metadata.setSeq(record.getSeq());
        metadata.setSenderId(record.getSenderId());
        metadata.setContentType(record.getContentType());
        metadata.setSendTime(record.getSendTime());
        Long createdAtMillis = record.getCreatedAt();
        metadata.setCreatedAt(createdAtMillis == null ? null : Instant.ofEpochMilli(createdAtMillis));
        return metadata;
    }

    private static MessageMutation mapMutation(ImMessageMutationRecord record) {
        MessageMutation mutation = new MessageMutation();
        mutation.setId(record.getMutationId());
        mutation.setServerMsgId(record.getServerMsgId());
        mutation.setConversationId(record.getConversationId());
        mutation.setMutationType(record.getMutationType());
        mutation.setOperatorUserId(record.getOperatorUserId());
        mutation.setOperatorName(record.getOperatorName());
        mutation.setTargetSenderId(record.getTargetSenderId());
        mutation.setTargetSenderName(record.getTargetSenderName());
        mutation.setReason(record.getReason());
        mutation.setMutationVersion(record.getMutationVersion());
        Long createdAtMillis = record.getCreatedAt();
        mutation.setCreatedAt(createdAtMillis == null ? null : Instant.ofEpochMilli(createdAtMillis));
        return mutation;
    }

    private String extractAttachmentId(String conversationId, long seq, byte[] content) {
        if (content == null || content.length == 0) {
            return null;
        }
        try {
            String id = objectMapper.readTree(content).path("attachmentId").asText(null);
            return id == null || id.isBlank() ? null : id;
        } catch (Exception ex) {
            CommonLoggers.POSTMASTER.warn(
                    "Failed to extract attachmentId from message content: conversationId={}, seq={}",
                    conversationId, seq, ex);
            return null;
        }
    }

    private String serializeOptions(MessageOptions options) {
        if (options == null || isEmptyOptions(options)) {
            return null;
        }
        return writeJson(options);
    }

    private String serializeAttributes(Map<String, String> attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return null;
        }
        return writeJson(attributes);
    }

    private static boolean isEmptyOptions(MessageOptions options) {
        return options.getNeedHistory() == null
                && options.getNeedConversation() == null
                && options.getNeedUnreadCount() == null
                && options.getNeedOnlinePush() == null
                && options.getNeedOfflinePush() == null
                && options.getSenderSync() == null
                && options.getNotification() == null
                && options.getNeedLastMessage() == null;
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to serialize history JSON field", ex);
        }
    }

    private MessageOptions readOptions(String json, String serverMsgId, Long seq) {
        if (json == null || json.isBlank()) {
            return new MessageOptions();
        }
        try {
            MessageOptions options = objectMapper.readValue(json, MessageOptions.class);
            return options == null ? new MessageOptions() : options;
        } catch (Exception ex) {
            CommonLoggers.POSTMASTER.warn(
                    "Failed to parse history options_json: serverMsgId={}, seq={}", serverMsgId, seq, ex);
            return new MessageOptions();
        }
    }

    private Map<String, String> readAttributes(String json, String serverMsgId, Long seq) {
        if (json == null || json.isBlank()) {
            return new HashMap<>();
        }
        try {
            Map<String, String> attrs = objectMapper.readValue(json, STRING_MAP_TYPE);
            return attrs == null ? new HashMap<>() : new HashMap<>(attrs);
        } catch (Exception ex) {
            CommonLoggers.POSTMASTER.warn(
                    "Failed to parse history attributes_json: serverMsgId={}, seq={}", serverMsgId, seq, ex);
            return new HashMap<>();
        }
    }

    /**
     * 按时间水位分批清理过期的客户端消息 ID 幂等映射，防止非时间分区部署下映射表无限膨胀。
     */
    public int deleteExpiredMappings(long cutoffEpochMillis, int batchLimit) {
        int limit = Math.max(1, batchLimit);
        Integer deleted = transactionTemplate.execute(status -> {
            List<Record3<String, String, String>> expired = dsl.select(
                            IM_MESSAGE_ID_MAPPING.CONVERSATION_ID,
                            IM_MESSAGE_ID_MAPPING.SENDER_ID,
                            IM_MESSAGE_ID_MAPPING.CLIENT_MSG_ID)
                    .from(IM_MESSAGE_ID_MAPPING)
                    .where(IM_MESSAGE_ID_MAPPING.CREATED_AT.gt(0L)
                            .and(IM_MESSAGE_ID_MAPPING.CREATED_AT.lt(cutoffEpochMillis)))
                    .orderBy(IM_MESSAGE_ID_MAPPING.CREATED_AT.asc())
                    .limit(limit)
                    .fetch();
            if (expired.isEmpty()) {
                return 0;
            }
            List<Row3<String, String, String>> keys = new ArrayList<>(expired.size());
            for (Record3<String, String, String> row : expired) {
                keys.add(DSL.row(row.value1(), row.value2(), row.value3()));
            }
            return dsl.deleteFrom(IM_MESSAGE_ID_MAPPING)
                    .where(DSL.row(
                                    IM_MESSAGE_ID_MAPPING.CONVERSATION_ID,
                                    IM_MESSAGE_ID_MAPPING.SENDER_ID,
                                    IM_MESSAGE_ID_MAPPING.CLIENT_MSG_ID)
                            .in(keys))
                    .execute();
        });
        return deleted == null ? 0 : deleted;
    }

    private record PendingMessage(
            String conversationId,
            String mappingId,
            String attachmentId,
            String optionsJson,
            String attributesJson,
            Message message) {
    }
}
