package com.cheeseocean.im.storage.jdbc.history;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.MessageMutationTypeEnum;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.AttachmentMetadata;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.storage.jdbc.business.JdbcSqlSupport;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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

/**
 * 关系型消息历史共享 JDBC 实现（PostgreSQL / MySQL 共用，通过 {@link SqlDialect} 适配方言差异）。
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

    private static final Column<HistoryRow, String> HIST_CONVERSATION_ID =
            Column.string("conversation_id", HistoryRow::conversationId);
    private static final Column<HistoryRow, Long> HIST_SEQ = Column.int64("seq", HistoryRow::seq);
    private static final Column<HistoryRow, String> HIST_CLIENT_MSG_ID =
            Column.string("client_msg_id", HistoryRow::clientMsgId);
    private static final Column<HistoryRow, String> HIST_SERVER_MSG_ID =
            Column.string("server_msg_id", HistoryRow::serverMsgId);
    private static final Column<HistoryRow, String> HIST_SENDER_ID = Column.string("sender_id", HistoryRow::senderId);
    private static final Column<HistoryRow, String> HIST_SENDER_NAME =
            Column.string("sender_name", HistoryRow::senderName);
    private static final Column<HistoryRow, String> HIST_RECEIVER_ID =
            Column.string("receiver_id", HistoryRow::receiverId);
    private static final Column<HistoryRow, String> HIST_GROUP_ID = Column.string("group_id", HistoryRow::groupId);
    private static final Column<HistoryRow, Integer> HIST_SESSION_TYPE =
            Column.int32("session_type", HistoryRow::sessionType);
    private static final Column<HistoryRow, Integer> HIST_CONTENT_TYPE =
            Column.int32("content_type", HistoryRow::contentType);
    private static final Column<HistoryRow, byte[]> HIST_CONTENT = Column.bytes("content", HistoryRow::content);
    private static final Column<HistoryRow, Long> HIST_SEND_TIME = Column.int64("send_time", HistoryRow::sendTime);
    private static final Column<HistoryRow, Long> HIST_CREATE_TIME =
            Column.int64("create_time", HistoryRow::createTime);
    private static final Column<HistoryRow, Integer> HIST_STATUS = Column.int32("status", HistoryRow::status);
    private static final Column<HistoryRow, Integer> HIST_PLATFORM_TYPE =
            Column.int32("platform_type", HistoryRow::platformType);
    private static final Column<HistoryRow, String> HIST_UNIQUE_ID = Column.string("unique_id", HistoryRow::uniqueId);
    private static final Column<HistoryRow, Integer> HIST_SOURCE = Column.int32("source", HistoryRow::source);
    private static final Column<HistoryRow, Boolean> HIST_NEED_UNREAD_COUNT =
            Column.bool("need_unread_count", HistoryRow::needUnreadCount);
    private static final Column<HistoryRow, String> HIST_OPTIONS_JSON =
            Column.string("options_json", HistoryRow::optionsJson);
    private static final Column<HistoryRow, String> HIST_ATTRIBUTES_JSON =
            Column.string("attributes_json", HistoryRow::attributesJson);
    private static final Column<HistoryRow, Long> HIST_CREATED_AT = Column.int64("created_at", HistoryRow::createdAt);

    private static final TableSpec<HistoryRow> HISTORY_TABLE = TableSpec.<HistoryRow>builder("im_message_history")
            .pk(HIST_CONVERSATION_ID)
            .pk(HIST_SEQ)
            .column(HIST_CLIENT_MSG_ID)
            .column(HIST_SERVER_MSG_ID)
            .column(HIST_SENDER_ID)
            .column(HIST_SENDER_NAME)
            .column(HIST_RECEIVER_ID)
            .column(HIST_GROUP_ID)
            .column(HIST_SESSION_TYPE)
            .column(HIST_CONTENT_TYPE)
            .column(HIST_CONTENT)
            .column(HIST_SEND_TIME)
            .column(HIST_CREATE_TIME)
            .column(HIST_STATUS)
            .column(HIST_PLATFORM_TYPE)
            .column(HIST_UNIQUE_ID)
            .column(HIST_SOURCE)
            .column(HIST_NEED_UNREAD_COUNT)
            .column(HIST_OPTIONS_JSON)
            .column(HIST_ATTRIBUTES_JSON)
            .column(HIST_CREATED_AT)
            .build();

    private static final Column<AttachmentRow, String> ATT_ID = Column.string("attachment_id", AttachmentRow::attachmentId);
    private static final Column<AttachmentRow, String> ATT_CONVERSATION_ID =
            Column.string("conversation_id", AttachmentRow::conversationId);
    private static final Column<AttachmentRow, String> ATT_SERVER_MSG_ID =
            Column.string("server_msg_id", AttachmentRow::serverMsgId);
    private static final Column<AttachmentRow, String> ATT_CLIENT_MSG_ID =
            Column.string("client_msg_id", AttachmentRow::clientMsgId);
    private static final Column<AttachmentRow, Long> ATT_SEQ = Column.int64("seq", AttachmentRow::seq);
    private static final Column<AttachmentRow, String> ATT_SENDER_ID = Column.string("sender_id", AttachmentRow::senderId);
    private static final Column<AttachmentRow, Integer> ATT_CONTENT_TYPE =
            Column.int32("content_type", AttachmentRow::contentType);
    private static final Column<AttachmentRow, Long> ATT_SEND_TIME = Column.int64("send_time", AttachmentRow::sendTime);
    private static final Column<AttachmentRow, Long> ATT_CREATED_AT = Column.int64("created_at", AttachmentRow::createdAt);

    private static final TableSpec<AttachmentRow> ATTACHMENT_TABLE =
            TableSpec.<AttachmentRow>builder("im_attachment_metadata")
                    .pk(ATT_ID)
                    .column(ATT_CONVERSATION_ID)
                    .column(ATT_SERVER_MSG_ID)
                    .column(ATT_CLIENT_MSG_ID)
                    .column(ATT_SEQ)
                    .column(ATT_SENDER_ID)
                    .column(ATT_CONTENT_TYPE)
                    .column(ATT_SEND_TIME)
                    .column(ATT_CREATED_AT)
                    .build();

    private static final Column<MappingRow, String> MAP_CONVERSATION_ID =
            Column.string("conversation_id", MappingRow::conversationId);
    private static final Column<MappingRow, String> MAP_SENDER_ID = Column.string("sender_id", MappingRow::senderId);
    private static final Column<MappingRow, String> MAP_CLIENT_MSG_ID =
            Column.string("client_msg_id", MappingRow::clientMsgId);
    private static final Column<MappingRow, String> MAP_SERVER_MSG_ID =
            Column.string("server_msg_id", MappingRow::serverMsgId);
    private static final Column<MappingRow, Long> MAP_SEQ = Column.int64("seq", MappingRow::seq);
    private static final Column<MappingRow, Long> MAP_SEND_TIME = Column.int64("send_time", MappingRow::sendTime);
    private static final Column<MappingRow, Long> MAP_CREATED_AT = Column.int64("created_at", MappingRow::createdAt);

    private static final TableSpec<MappingRow> MAPPING_TABLE = TableSpec.<MappingRow>builder("im_message_id_mapping")
            .pk(MAP_CONVERSATION_ID)
            .pk(MAP_SENDER_ID)
            .pk(MAP_CLIENT_MSG_ID)
            .column(MAP_SERVER_MSG_ID)
            .column(MAP_SEQ)
            .column(MAP_SEND_TIME)
            .column(MAP_CREATED_AT)
            .build();

    private static final Column<MutationRow, String> MUT_ID = Column.string("mutation_id", MutationRow::mutationId);
    private static final Column<MutationRow, String> MUT_SERVER_MSG_ID =
            Column.string("server_msg_id", MutationRow::serverMsgId);
    private static final Column<MutationRow, String> MUT_CONVERSATION_ID =
            Column.string("conversation_id", MutationRow::conversationId);
    private static final Column<MutationRow, Integer> MUT_TYPE =
            Column.int32("mutation_type", MutationRow::mutationType);
    private static final Column<MutationRow, String> MUT_OPERATOR_USER_ID =
            Column.string("operator_user_id", MutationRow::operatorUserId);
    private static final Column<MutationRow, String> MUT_OPERATOR_NAME =
            Column.string("operator_name", MutationRow::operatorName);
    private static final Column<MutationRow, String> MUT_TARGET_SENDER_ID =
            Column.string("target_sender_id", MutationRow::targetSenderId);
    private static final Column<MutationRow, String> MUT_TARGET_SENDER_NAME =
            Column.string("target_sender_name", MutationRow::targetSenderName);
    private static final Column<MutationRow, String> MUT_REASON = Column.string("reason", MutationRow::reason);
    private static final Column<MutationRow, Long> MUT_VERSION =
            Column.int64("mutation_version", MutationRow::mutationVersion);
    private static final Column<MutationRow, Long> MUT_CREATED_AT = Column.int64("created_at", MutationRow::createdAt);

    private static final TableSpec<MutationRow> MUTATION_TABLE = TableSpec.<MutationRow>builder("im_message_mutation")
            .pk(MUT_ID)
            .column(MUT_SERVER_MSG_ID)
            .column(MUT_CONVERSATION_ID)
            .column(MUT_TYPE)
            .column(MUT_OPERATOR_USER_ID)
            .column(MUT_OPERATOR_NAME)
            .column(MUT_TARGET_SENDER_ID)
            .column(MUT_TARGET_SENDER_NAME)
            .column(MUT_REASON)
            .column(MUT_VERSION)
            .column(MUT_CREATED_AT)
            .build();

    private static final String SQL_COUNT_UNREAD = """
            SELECT COUNT(*)
            FROM im_message_history m
            LEFT JOIN im_message_mutation mu
                   ON mu.server_msg_id = m.server_msg_id
                  AND mu.mutation_type = ?
            WHERE m.conversation_id = ?
              AND m.seq > ?
              AND m.seq <= ?
              AND m.sender_id <> ?
              AND COALESCE(m.status, 0) <> ?
              AND m.need_unread_count = TRUE
              AND mu.mutation_id IS NULL
            """;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final String insertHistoryIgnoreSql;
    private final String insertAttachmentIgnoreSql;
    private final String insertMappingIgnoreSql;
    private final String insertMutationIgnoreSql;
    private final RowMapper<MessageSlot> slotRowMapper;
    private final RowMapper<MessageIdMapping> mappingRowMapper;
    private final RowMapper<AttachmentMetadata> attachmentRowMapper;
    private final RowMapper<MessageMutation> mutationRowMapper;

    public JdbcMessageHistoryRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        Objects.requireNonNull(dialect, "dialect");
        this.insertHistoryIgnoreSql = dialect.insertIgnore(HISTORY_TABLE);
        this.insertAttachmentIgnoreSql = dialect.insertIgnore(ATTACHMENT_TABLE);
        this.insertMappingIgnoreSql = dialect.insertIgnore(MAPPING_TABLE);
        this.insertMutationIgnoreSql = dialect.insertIgnore(MUTATION_TABLE);
        this.slotRowMapper = this::mapSlot;
        this.mappingRowMapper = JdbcMessageHistoryRepository::mapMapping;
        this.attachmentRowMapper = JdbcMessageHistoryRepository::mapAttachment;
        this.mutationRowMapper = JdbcMessageHistoryRepository::mapMutation;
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
                        int[] historyCounts = insertHistoryBatch(chunk, nowMillis);
                        verifyHistoryConflicts(chunk, historyCounts);
                    }
                    if (!attachmentsSorted.isEmpty()) {
                        for (List<PendingMessage> chunk : JdbcSqlSupport.chunked(
                                attachmentsSorted, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
                            insertAttachmentBatch(chunk, nowMillis);
                        }
                    }
                    for (List<PendingMessage> chunk : JdbcSqlSupport.chunked(
                            mappingsSorted, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
                        int[] mappingCounts = insertMappingBatch(chunk, nowMillis);
                        verifyMappingConflicts(chunk, mappingCounts);
                    }
                }));
    }

    private int[] insertHistoryBatch(List<PendingMessage> pending, long nowMillis) {
        List<HistoryRow> rows = new ArrayList<>(pending.size());
        for (PendingMessage entry : pending) {
            Message message = entry.message();
            boolean needUnread = message.getOptions() == null
                    || !Boolean.FALSE.equals(message.getOptions().getNeedUnreadCount());
            rows.add(new HistoryRow(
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
                    entry.optionsJson(),
                    entry.attributesJson(),
                    nowMillis));
        }
        return jdbcTemplate.batchUpdate(insertHistoryIgnoreSql, HISTORY_TABLE.batchSetter(rows));
    }

    private void verifyHistoryConflicts(List<PendingMessage> pending, int[] counts) {
        Map<String, List<PendingMessage>> suspectsByConv = new LinkedHashMap<>();
        for (int i = 0; i < pending.size(); i++) {
            int updated = i < counts.length ? counts[i] : 0;
            if (updated == 0 || updated == Statement.SUCCESS_NO_INFO) {
                PendingMessage entry = pending.get(i);
                suspectsByConv.computeIfAbsent(entry.conversationId(), ignored -> new ArrayList<>()).add(entry);
            }
        }
        if (suspectsByConv.isEmpty()) {
            return;
        }
        for (Map.Entry<String, List<PendingMessage>> convEntry : suspectsByConv.entrySet()) {
            String conversationId = convEntry.getKey();
            List<PendingMessage> suspects = convEntry.getValue();
            Set<Long> seqs = new LinkedHashSet<>(suspects.size());
            for (PendingMessage entry : suspects) {
                seqs.add(entry.message().getSeq());
            }
            Map<Long, String> storedServerMsgIds = new HashMap<>(seqs.size());
            for (List<Long> chunk : JdbcSqlSupport.chunked(seqs)) {
                String sql = "SELECT seq, server_msg_id FROM im_message_history WHERE conversation_id = ? AND seq IN ("
                        + JdbcSqlSupport.placeholders(chunk.size()) + ")";
                List<Object> params = new ArrayList<>(chunk.size() + 1);
                params.add(conversationId);
                params.addAll(chunk);
                jdbcTemplate.query(sql, rs -> {
                    storedServerMsgIds.put(rs.getLong("seq"), rs.getString("server_msg_id"));
                }, params.toArray());
            }
            for (PendingMessage entry : suspects) {
                long seq = entry.message().getSeq();
                String storedServerMsgId = storedServerMsgIds.get(seq);
                if (!Objects.equals(storedServerMsgId, entry.message().getServerMsgId())) {
                    throw new DataIntegrityViolationException(
                            "Conflicting im_message_history identity for conversationId=" + conversationId
                                    + ", seq=" + seq);
                }
            }
        }
    }

    private void insertAttachmentBatch(List<PendingMessage> attachments, long nowMillis) {
        List<AttachmentRow> rows = new ArrayList<>(attachments.size());
        for (PendingMessage entry : attachments) {
            Message message = entry.message();
            rows.add(new AttachmentRow(
                    entry.attachmentId(),
                    entry.conversationId(),
                    message.getServerMsgId(),
                    message.getClientMsgId(),
                    message.getSeq(),
                    message.getSenderId(),
                    message.getContentType() == null ? null : message.getContentType().getCode(),
                    message.getSendTime(),
                    nowMillis));
        }
        jdbcTemplate.batchUpdate(insertAttachmentIgnoreSql, ATTACHMENT_TABLE.batchSetter(rows));
    }

    private int[] insertMappingBatch(List<PendingMessage> pending, long nowMillis) {
        List<MappingRow> rows = new ArrayList<>(pending.size());
        for (PendingMessage entry : pending) {
            Message message = entry.message();
            rows.add(new MappingRow(
                    entry.conversationId(),
                    message.getSenderId(),
                    message.getClientMsgId(),
                    message.getServerMsgId(),
                    message.getSeq(),
                    message.getSendTime(),
                    nowMillis));
        }
        return jdbcTemplate.batchUpdate(insertMappingIgnoreSql, MAPPING_TABLE.batchSetter(rows));
    }

    private void verifyMappingConflicts(List<PendingMessage> pending, int[] counts) {
        Map<String, List<PendingMessage>> suspectsByConv = new LinkedHashMap<>();
        for (int i = 0; i < pending.size(); i++) {
            int updated = i < counts.length ? counts[i] : 0;
            if (updated == 0 || updated == Statement.SUCCESS_NO_INFO) {
                PendingMessage entry = pending.get(i);
                suspectsByConv.computeIfAbsent(entry.conversationId(), ignored -> new ArrayList<>()).add(entry);
            }
        }
        if (suspectsByConv.isEmpty()) {
            return;
        }
        for (Map.Entry<String, List<PendingMessage>> convEntry : suspectsByConv.entrySet()) {
            String conversationId = convEntry.getKey();
            List<PendingMessage> suspects = convEntry.getValue();
            Set<String> clientMsgIds = new LinkedHashSet<>(suspects.size());
            for (PendingMessage entry : suspects) {
                clientMsgIds.add(entry.message().getClientMsgId());
            }
            Map<String, MessageIdMapping> storedById = new HashMap<>(suspects.size());
            for (List<String> chunk : JdbcSqlSupport.chunked(clientMsgIds)) {
                String sql = MAPPING_TABLE.selectFromSql()
                        + "WHERE conversation_id = ? AND client_msg_id IN ("
                        + JdbcSqlSupport.placeholders(chunk.size()) + ")";
                List<Object> params = new ArrayList<>(chunk.size() + 1);
                params.add(conversationId);
                params.addAll(chunk);
                for (MessageIdMapping row : jdbcTemplate.query(sql, mappingRowMapper, params.toArray())) {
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
                    throw new DataIntegrityViolationException(
                            "Conflicting message_id_mapping identity for mappingId=" + entry.mappingId());
                }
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
        if (JdbcSqlSupport.isBlank(conversationId) || limit <= 0) {
            return List.of();
        }
        int effectiveLimit = Math.min(limit, MAX_PAGE_LIMIT);
        String sql = HISTORY_TABLE.selectFromSql()
                + "WHERE conversation_id = ? ORDER BY seq DESC LIMIT ?";
        return jdbcTemplate.query(sql, slotRowMapper, conversationId, effectiveLimit);
    }

    @Override
    public MessageRangeSlice findMessagesBySeqRange(
            String conversationId,
            long beginSeq,
            long endSeq,
            int limit) {
        if (JdbcSqlSupport.isBlank(conversationId)
                || beginSeq <= 0L || endSeq <= 0L || endSeq < beginSeq || limit <= 0) {
            return new MessageRangeSlice(List.of(), Math.max(0L, beginSeq - 1L), true, 0);
        }
        int effectiveLimit = Math.min(limit, MAX_PAGE_LIMIT);
        int probeLimit = effectiveLimit + 1;
        String sql = HISTORY_TABLE.selectFromSql()
                + "WHERE conversation_id = ? AND seq >= ? AND seq <= ? ORDER BY seq ASC LIMIT ?";
        List<MessageSlot> rows = jdbcTemplate.query(sql, slotRowMapper, conversationId, beginSeq, endSeq, probeLimit);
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
        List<MessageSlot> rows = jdbcTemplate.query(HISTORY_TABLE.selectByPkSql(), slotRowMapper, conversationId, seq);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public AttachmentMetadata findAttachmentMetadata(String attachmentId) {
        if (JdbcSqlSupport.isBlank(attachmentId)) {
            return null;
        }
        List<AttachmentMetadata> rows = jdbcTemplate.query(
                ATTACHMENT_TABLE.selectByPkSql(), attachmentRowMapper, attachmentId);
        return rows.isEmpty() ? null : rows.get(0);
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
            String sql = MUTATION_TABLE.selectFromSql()
                    + "WHERE mutation_id IN (" + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            results.addAll(jdbcTemplate.query(sql, mutationRowMapper, chunk.toArray()));
        }
        return results;
    }

    @Override
    public MessageIdMapping findMappingByServerMessageId(String serverMsgId) {
        if (JdbcSqlSupport.isBlank(serverMsgId)) {
            return null;
        }
        String sql = MAPPING_TABLE.selectFromSql() + "WHERE server_msg_id = ? LIMIT 1";
        List<MessageIdMapping> rows = jdbcTemplate.query(sql, mappingRowMapper, serverMsgId);
        return rows.isEmpty() ? null : rows.get(0);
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
        List<MessageIdMapping> rows = jdbcTemplate.query(
                MAPPING_TABLE.selectByPkSql(), mappingRowMapper, conversationId, senderId, clientMsgId);
        return rows.isEmpty() ? null : rows.get(0);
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
            String sql = MAPPING_TABLE.selectFromSql()
                    + "WHERE server_msg_id IN (" + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<MessageIdMapping> rows = jdbcTemplate.query(sql, mappingRowMapper, chunk.toArray());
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
            String sql = "SELECT seq FROM im_message_history WHERE conversation_id = ? AND seq IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            Object[] args = new Object[chunk.size() + 1];
            args[0] = conversationId;
            for (int i = 0; i < chunk.size(); i++) {
                args[i + 1] = chunk.get(i);
            }
            present.addAll(jdbcTemplate.query(sql, (rs, rowNum) -> rs.getLong(1), args));
        }
        return present;
    }

    @Override
    public long countUnreadMessages(String conversationId, String readerUserId, long afterSeq, long upToSeq) {
        if (JdbcSqlSupport.isBlank(conversationId)
                || JdbcSqlSupport.isBlank(readerUserId)
                || upToSeq <= afterSeq) {
            return 0L;
        }
        Long count = jdbcTemplate.queryForObject(
                SQL_COUNT_UNREAD,
                Long.class,
                MessageMutationTypeEnum.REVOKED.getCode(),
                conversationId,
                afterSeq,
                upToSeq,
                readerUserId,
                MessageStatus.REVOKED.getCode());
        return count == null ? 0L : Math.max(0L, count);
    }

    @Override
    public MessageMutation findMutationById(String mutationId) {
        if (JdbcSqlSupport.isBlank(mutationId)) {
            return null;
        }
        List<MessageMutation> rows = jdbcTemplate.query(MUTATION_TABLE.selectByPkSql(), mutationRowMapper, mutationId);
        return rows.isEmpty() ? null : rows.get(0);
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
        MutationRow row = new MutationRow(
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
                createdAtMillis);
        jdbcTemplate.update(insertMutationIgnoreSql, MUTATION_TABLE.setter(row));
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
        String sql = MUTATION_TABLE.selectFromSql()
                + "WHERE conversation_id = ? AND (created_at, mutation_id) > (?, ?) "
                + "ORDER BY created_at ASC, mutation_id ASC LIMIT ?";
        return jdbcTemplate.query(sql, mutationRowMapper, conversationId, cursorMillis, cursorId, effectiveLimit);
    }

    private MessageSlot mapSlot(ResultSet rs, int rowNum) throws SQLException {
        Long seq = HIST_SEQ.read(rs);
        String serverMsgId = HIST_SERVER_MSG_ID.read(rs);
        MessageSlot slot = new MessageSlot();
        slot.setSeq(seq);
        slot.setClientMsgId(HIST_CLIENT_MSG_ID.read(rs));
        slot.setServerMsgId(serverMsgId);
        slot.setSenderId(HIST_SENDER_ID.read(rs));
        slot.setSenderName(HIST_SENDER_NAME.read(rs));
        slot.setReceiverId(HIST_RECEIVER_ID.read(rs));
        slot.setGroupId(HIST_GROUP_ID.read(rs));
        slot.setSessionType(HIST_SESSION_TYPE.read(rs));
        slot.setContentType(HIST_CONTENT_TYPE.read(rs));
        slot.setContent(HIST_CONTENT.read(rs));
        slot.setSendTime(HIST_SEND_TIME.read(rs));
        slot.setCreateTime(HIST_CREATE_TIME.read(rs));
        slot.setStatus(HIST_STATUS.read(rs));
        slot.setPlatformType(HIST_PLATFORM_TYPE.read(rs));
        slot.setUniqueId(HIST_UNIQUE_ID.read(rs));
        slot.setSource(HIST_SOURCE.read(rs));
        slot.setOptions(readOptions(HIST_OPTIONS_JSON.read(rs), serverMsgId, seq));
        slot.setAttributes(readAttributes(HIST_ATTRIBUTES_JSON.read(rs), serverMsgId, seq));
        return slot;
    }

    private static MessageIdMapping mapMapping(ResultSet rs, int rowNum) throws SQLException {
        String conversationId = MAP_CONVERSATION_ID.read(rs);
        String senderId = MAP_SENDER_ID.read(rs);
        String clientMsgId = MAP_CLIENT_MSG_ID.read(rs);
        MessageIdMapping mapping = new MessageIdMapping();
        mapping.setId(mappingId(conversationId, senderId, clientMsgId));
        mapping.setConversationId(conversationId);
        mapping.setClientMsgId(clientMsgId);
        mapping.setServerMsgId(MAP_SERVER_MSG_ID.read(rs));
        mapping.setSeq(MAP_SEQ.read(rs));
        mapping.setSenderId(senderId);
        mapping.setSendTime(MAP_SEND_TIME.read(rs));
        Long createdAtMillis = MAP_CREATED_AT.read(rs);
        mapping.setCreatedAt(createdAtMillis == null ? null : Instant.ofEpochMilli(createdAtMillis));
        return mapping;
    }

    private static AttachmentMetadata mapAttachment(ResultSet rs, int rowNum) throws SQLException {
        AttachmentMetadata metadata = new AttachmentMetadata();
        metadata.setId(ATT_ID.read(rs));
        metadata.setConversationId(ATT_CONVERSATION_ID.read(rs));
        metadata.setServerMsgId(ATT_SERVER_MSG_ID.read(rs));
        metadata.setClientMsgId(ATT_CLIENT_MSG_ID.read(rs));
        metadata.setSeq(ATT_SEQ.read(rs));
        metadata.setSenderId(ATT_SENDER_ID.read(rs));
        metadata.setContentType(ATT_CONTENT_TYPE.read(rs));
        metadata.setSendTime(ATT_SEND_TIME.read(rs));
        Long createdAtMillis = ATT_CREATED_AT.read(rs);
        metadata.setCreatedAt(createdAtMillis == null ? null : Instant.ofEpochMilli(createdAtMillis));
        return metadata;
    }

    private static MessageMutation mapMutation(ResultSet rs, int rowNum) throws SQLException {
        MessageMutation mutation = new MessageMutation();
        mutation.setId(MUT_ID.read(rs));
        mutation.setServerMsgId(MUT_SERVER_MSG_ID.read(rs));
        mutation.setConversationId(MUT_CONVERSATION_ID.read(rs));
        mutation.setMutationType(MUT_TYPE.read(rs));
        mutation.setOperatorUserId(MUT_OPERATOR_USER_ID.read(rs));
        mutation.setOperatorName(MUT_OPERATOR_NAME.read(rs));
        mutation.setTargetSenderId(MUT_TARGET_SENDER_ID.read(rs));
        mutation.setTargetSenderName(MUT_TARGET_SENDER_NAME.read(rs));
        mutation.setReason(MUT_REASON.read(rs));
        mutation.setMutationVersion(MUT_VERSION.read(rs));
        Long createdAtMillis = MUT_CREATED_AT.read(rs);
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

    private record HistoryRow(
            String conversationId,
            long seq,
            String clientMsgId,
            String serverMsgId,
            String senderId,
            String senderName,
            String receiverId,
            String groupId,
            Integer sessionType,
            Integer contentType,
            byte[] content,
            Long sendTime,
            Long createTime,
            Integer status,
            Integer platformType,
            String uniqueId,
            Integer source,
            boolean needUnreadCount,
            String optionsJson,
            String attributesJson,
            long createdAt) {
    }

    private record AttachmentRow(
            String attachmentId,
            String conversationId,
            String serverMsgId,
            String clientMsgId,
            long seq,
            String senderId,
            Integer contentType,
            Long sendTime,
            long createdAt) {
    }

    private record MappingRow(
            String conversationId,
            String senderId,
            String clientMsgId,
            String serverMsgId,
            long seq,
            Long sendTime,
            long createdAt) {
    }

    private record MutationRow(
            String mutationId,
            String serverMsgId,
            String conversationId,
            Integer mutationType,
            String operatorUserId,
            String operatorName,
            String targetSenderId,
            String targetSenderName,
            String reason,
            Long mutationVersion,
            long createdAt) {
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
