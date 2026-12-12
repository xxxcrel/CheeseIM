package com.cheeseocean.im.storage.jdbc.history;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.AttachmentMetadata;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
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
 * <p>消息采用一行一条的 {@code (conversation_id, seq)} 主键布局；批量持久化在单一本地事务内按
 * {@code (conversation_id, seq)} 稳定排序依次写入历史、附件与映射，并在映射冲突时严格校验已落盘
 * {@code (serverMsgId, seq)} 一致性，不一致则整批回滚。</p>
 *
 * @author xxxcrel
 */
public class JdbcMessageHistoryRepository implements MessageHistoryRepository {

    private static final int IN_CLAUSE_CHUNK_SIZE = 500;
    private static final String REVOKED_SUFFIX = ":REVOKED";
    private static final TypeReference<Map<String, String>> STRING_MAP_TYPE = new TypeReference<>() {
    };

    private static final String SQL_SELECT_HISTORY_COLUMNS = """
            SELECT seq, client_msg_id, server_msg_id, sender_id, sender_name,
                   receiver_id, group_id, session_type, content_type, content,
                   send_time, create_time, status, platform_type, unique_id,
                   source, options_json, attributes_json
            FROM im_message_history
            """;

    private static final String SQL_SELECT_MAPPING_COLUMNS = """
            SELECT mapping_id, conversation_id, client_msg_id, server_msg_id,
                   seq, sender_id, send_time, created_at
            FROM im_message_id_mapping
            """;

    private static final String SQL_SELECT_MUTATION_COLUMNS = """
            SELECT mutation_id, server_msg_id, conversation_id, mutation_type,
                   operator_user_id, operator_name, target_sender_id, target_sender_name,
                   reason, mutation_version, created_at
            FROM im_message_mutation
            """;

    private static final String SQL_COUNT_UNREAD = """
            SELECT COUNT(*)
            FROM im_message_history m
            LEFT JOIN im_message_mutation mu
                   ON mu.mutation_id = CONCAT(m.server_msg_id, ':REVOKED')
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
    private final SqlDialect dialect;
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
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.slotRowMapper = this::mapSlot;
        this.mappingRowMapper = this::mapMapping;
        this.attachmentRowMapper = this::mapAttachment;
        this.mutationRowMapper = this::mapMutation;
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
            if (conversationId == null || conversationId.isBlank()) {
                throw new IllegalArgumentException("HistoryEvent requires conversationId");
            }
            for (Message message : messages) {
                if (message == null) {
                    continue;
                }
                String mappingId = mappingId(conversationId, message.getSenderId(), message.getClientMsgId());
                String attachmentId = (message.getContentType() != null && message.getContentType().hasAttachment())
                        ? extractAttachmentId(message.getContent())
                        : null;
                pending.add(new PendingMessage(conversationId, mappingId, attachmentId, message));
            }
        }
        if (pending.isEmpty()) {
            return;
        }

        // 按主键顺序稳定排序，降低 B+Tree 页分裂并避免并发批写死锁。
        pending.sort(Comparator.comparing(PendingMessage::conversationId)
                .thenComparingLong(entry -> entry.message().getSeq() == null ? 0L : entry.message().getSeq()));

        List<PendingMessage> attachments = pending.stream()
                .filter(entry -> entry.attachmentId() != null)
                .toList();
        Timestamp now = Timestamp.from(Instant.now());

        transactionTemplate.executeWithoutResult(status -> {
            insertHistoryBatch(pending, now);
            if (!attachments.isEmpty()) {
                insertAttachmentBatch(attachments, now);
            }
            int[] mappingCounts = insertMappingBatch(pending, now);
            verifyMappingConflicts(pending, mappingCounts);
        });
    }

    private void insertHistoryBatch(List<PendingMessage> pending, Timestamp now) {
        jdbcTemplate.batchUpdate(dialect.insertHistoryIgnoreSql(), new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                PendingMessage entry = pending.get(i);
                Message message = entry.message();
                ps.setString(1, entry.conversationId());
                setNullableLong(ps, 2, message.getSeq());
                ps.setString(3, message.getClientMsgId());
                ps.setString(4, message.getServerMsgId());
                ps.setString(5, message.getSenderId());
                ps.setString(6, message.getSenderNickName());
                ps.setString(7, message.getReceiverId());
                ps.setString(8, message.getGroupId());
                setNullableInt(ps, 9, message.getChatType() == null ? null : message.getChatType().getCode());
                setNullableInt(ps, 10, message.getContentType() == null ? null : message.getContentType().getCode());
                if (message.getContent() == null) {
                    ps.setNull(11, Types.BINARY);
                } else {
                    ps.setBytes(11, message.getContent());
                }
                setNullableLong(ps, 12, message.getSendTime());
                setNullableLong(ps, 13, message.getCreateTime());
                setNullableInt(ps, 14, message.getStatus() == null ? null : message.getStatus().getCode());
                setNullableInt(ps, 15, message.getPlatformType() == null ? null : message.getPlatformType().getCode());
                ps.setString(16, message.getUniqueId());
                setNullableInt(ps, 17, message.getSource() == null ? null : message.getSource().getCode());
                boolean needUnread = message.getOptions() == null
                        || !Boolean.FALSE.equals(message.getOptions().getNeedUnreadCount());
                ps.setBoolean(18, needUnread);
                ps.setString(19, writeJson(message.getOptions()));
                ps.setString(20, writeJson(message.getAttributes()));
                ps.setTimestamp(21, now);
            }

            @Override
            public int getBatchSize() {
                return pending.size();
            }
        });
    }

    private void insertAttachmentBatch(List<PendingMessage> attachments, Timestamp now) {
        jdbcTemplate.batchUpdate(dialect.insertAttachmentIgnoreSql(), new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                PendingMessage entry = attachments.get(i);
                Message message = entry.message();
                ps.setString(1, entry.attachmentId());
                ps.setString(2, entry.conversationId());
                ps.setString(3, message.getServerMsgId());
                ps.setString(4, message.getClientMsgId());
                setNullableLong(ps, 5, message.getSeq());
                ps.setString(6, message.getSenderId());
                setNullableInt(ps, 7, message.getContentType() == null ? null : message.getContentType().getCode());
                setNullableLong(ps, 8, message.getSendTime());
                ps.setTimestamp(9, now);
            }

            @Override
            public int getBatchSize() {
                return attachments.size();
            }
        });
    }

    private int[] insertMappingBatch(List<PendingMessage> pending, Timestamp now) {
        return jdbcTemplate.batchUpdate(dialect.insertMappingIgnoreSql(), new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                PendingMessage entry = pending.get(i);
                Message message = entry.message();
                ps.setString(1, entry.mappingId());
                ps.setString(2, entry.conversationId());
                ps.setString(3, message.getSenderId());
                ps.setString(4, message.getClientMsgId());
                ps.setString(5, message.getServerMsgId());
                setNullableLong(ps, 6, message.getSeq());
                setNullableLong(ps, 7, message.getSendTime());
                ps.setTimestamp(8, now);
            }

            @Override
            public int getBatchSize() {
                return pending.size();
            }
        });
    }

    private void verifyMappingConflicts(List<PendingMessage> pending, int[] counts) {
        List<PendingMessage> suspects = new ArrayList<>();
        for (int i = 0; i < pending.size(); i++) {
            int updated = i < counts.length ? counts[i] : 0;
            if (updated == 0 || updated == Statement.SUCCESS_NO_INFO) {
                suspects.add(pending.get(i));
            }
        }
        if (suspects.isEmpty()) {
            return;
        }
        Set<String> suspectIds = new LinkedHashSet<>();
        for (PendingMessage entry : suspects) {
            suspectIds.add(entry.mappingId());
        }
        Map<String, MessageIdMapping> storedById = findMappingsByIds(suspectIds);
        for (PendingMessage entry : suspects) {
            Message incoming = entry.message();
            MessageIdMapping stored = storedById.get(entry.mappingId());
            if (stored == null) {
                stored = findMappingByClientMessageId(
                        entry.conversationId(), incoming.getSenderId(), incoming.getClientMsgId());
            }
            if (stored == null
                    || !Objects.equals(stored.getServerMsgId(), incoming.getServerMsgId())
                    || !Objects.equals(stored.getSeq(), incoming.getSeq())) {
                throw new DataIntegrityViolationException(
                        "Conflicting message_id_mapping identity for mappingId=" + entry.mappingId());
            }
        }
    }

    private Map<String, MessageIdMapping> findMappingsByIds(Set<String> mappingIds) {
        if (mappingIds.isEmpty()) {
            return Map.of();
        }
        Map<String, MessageIdMapping> result = new LinkedHashMap<>();
        for (List<String> chunk : chunked(mappingIds)) {
            String sql = SQL_SELECT_MAPPING_COLUMNS + "WHERE mapping_id IN (" + placeholders(chunk.size()) + ")";
            List<MessageIdMapping> rows = jdbcTemplate.query(sql, mappingRowMapper, chunk.toArray());
            for (MessageIdMapping row : rows) {
                if (row != null && row.getId() != null) {
                    result.putIfAbsent(row.getId(), row);
                }
            }
        }
        return result;
    }

    public static String mappingId(String conversationId, String senderId, String clientMsgId) {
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

    @Override
    public List<MessageSlot> findRecentMessages(String conversationId, int limit) {
        if (conversationId == null || conversationId.isBlank() || limit <= 0) {
            return List.of();
        }
        String sql = SQL_SELECT_HISTORY_COLUMNS
                + "WHERE conversation_id = ? ORDER BY seq DESC LIMIT ?";
        return jdbcTemplate.query(sql, slotRowMapper, conversationId, limit);
    }

    @Override
    public MessageRangeSlice findMessagesBySeqRange(
            String conversationId,
            long beginSeq,
            long endSeq,
            int limit) {
        if (conversationId == null || conversationId.isBlank()
                || beginSeq <= 0L || endSeq <= 0L || endSeq < beginSeq || limit <= 0) {
            return new MessageRangeSlice(List.of(), Math.max(0L, beginSeq - 1L), true, 0);
        }
        int probeLimit = limit == Integer.MAX_VALUE ? Integer.MAX_VALUE : limit + 1;
        String sql = SQL_SELECT_HISTORY_COLUMNS
                + "WHERE conversation_id = ? AND seq >= ? AND seq <= ? ORDER BY seq ASC LIMIT ?";
        List<MessageSlot> rows = jdbcTemplate.query(sql, slotRowMapper, conversationId, beginSeq, endSeq, probeLimit);
        if (rows.size() > limit) {
            List<MessageSlot> page = new ArrayList<>(rows.subList(0, limit));
            long coveredEndSeq = page.get(page.size() - 1).getSeq();
            return new MessageRangeSlice(page, coveredEndSeq, false, 1);
        }
        return new MessageRangeSlice(rows, endSeq, true, rows.isEmpty() ? 0 : 1);
    }

    @Override
    public MessageSlot findSlot(String conversationId, long seq) {
        if (conversationId == null || conversationId.isBlank() || seq <= 0L) {
            return null;
        }
        String sql = SQL_SELECT_HISTORY_COLUMNS + "WHERE conversation_id = ? AND seq = ?";
        List<MessageSlot> rows = jdbcTemplate.query(sql, slotRowMapper, conversationId, seq);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public AttachmentMetadata findAttachmentMetadata(String attachmentId) {
        if (attachmentId == null || attachmentId.isBlank()) {
            return null;
        }
        String sql = """
                SELECT attachment_id, conversation_id, server_msg_id, client_msg_id,
                       seq, sender_id, content_type, send_time, created_at
                FROM im_attachment_metadata
                WHERE attachment_id = ?
                """;
        List<AttachmentMetadata> rows = jdbcTemplate.query(sql, attachmentRowMapper, attachmentId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public List<MessageMutation> findRevokedMutations(List<String> serverMsgIds) {
        if (serverMsgIds == null || serverMsgIds.isEmpty()) {
            return List.of();
        }
        Set<String> mutationIds = new LinkedHashSet<>();
        for (String id : serverMsgIds) {
            if (id != null && !id.isBlank()) {
                mutationIds.add(id + REVOKED_SUFFIX);
            }
        }
        if (mutationIds.isEmpty()) {
            return List.of();
        }
        List<MessageMutation> results = new ArrayList<>(mutationIds.size());
        for (List<String> chunk : chunked(mutationIds)) {
            String sql = SQL_SELECT_MUTATION_COLUMNS
                    + "WHERE mutation_id IN (" + placeholders(chunk.size()) + ")";
            results.addAll(jdbcTemplate.query(sql, mutationRowMapper, chunk.toArray()));
        }
        return results;
    }

    @Override
    public MessageIdMapping findMappingByServerMessageId(String serverMsgId) {
        if (serverMsgId == null || serverMsgId.isBlank()) {
            return null;
        }
        String sql = SQL_SELECT_MAPPING_COLUMNS + "WHERE server_msg_id = ? LIMIT 1";
        List<MessageIdMapping> rows = jdbcTemplate.query(sql, mappingRowMapper, serverMsgId);
        return rows.isEmpty() ? null : rows.get(0);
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
        String id = mappingId(conversationId, senderId, clientMsgId);
        String byIdSql = SQL_SELECT_MAPPING_COLUMNS + "WHERE mapping_id = ? AND conversation_id = ?";
        List<MessageIdMapping> byId = jdbcTemplate.query(byIdSql, mappingRowMapper, id, conversationId);
        if (!byId.isEmpty()) {
            return byId.get(0);
        }
        String byTupleSql = SQL_SELECT_MAPPING_COLUMNS
                + "WHERE conversation_id = ? AND sender_id = ? AND client_msg_id = ? LIMIT 1";
        List<MessageIdMapping> byTuple = jdbcTemplate.query(
                byTupleSql, mappingRowMapper, conversationId, senderId, clientMsgId);
        return byTuple.isEmpty() ? null : byTuple.get(0);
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
        Map<String, MessageIdMapping> mappings = new LinkedHashMap<>();
        for (List<String> chunk : chunked(ids)) {
            String sql = SQL_SELECT_MAPPING_COLUMNS
                    + "WHERE server_msg_id IN (" + placeholders(chunk.size()) + ")";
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
        if (conversationId == null || conversationId.isBlank() || seqs == null || seqs.isEmpty()) {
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
        for (List<Long> chunk : chunked(targetSeqs)) {
            String sql = "SELECT seq FROM im_message_history WHERE conversation_id = ? AND seq IN ("
                    + placeholders(chunk.size()) + ")";
            Object[] args = new Object[chunk.size() + 1];
            args[0] = conversationId;
            for (int i = 0; i < chunk.size(); i++) {
                args[i + 1] = chunk.get(i);
            }
            List<Long> found = jdbcTemplate.query(sql, (rs, rowNum) -> rs.getLong(1), args);
            present.addAll(found);
        }
        return present;
    }

    @Override
    public long countUnreadMessages(String conversationId, String readerUserId, long afterSeq, long upToSeq) {
        if (conversationId == null || conversationId.isBlank()
                || readerUserId == null || readerUserId.isBlank()
                || upToSeq <= afterSeq) {
            return 0L;
        }
        Long count = jdbcTemplate.queryForObject(
                SQL_COUNT_UNREAD,
                Long.class,
                conversationId,
                afterSeq,
                upToSeq,
                readerUserId,
                MessageStatus.REVOKED.getCode());
        return count == null ? 0L : Math.max(0L, count);
    }

    @Override
    public MessageMutation findMutationById(String mutationId) {
        if (mutationId == null || mutationId.isBlank()) {
            return null;
        }
        String sql = SQL_SELECT_MUTATION_COLUMNS + "WHERE mutation_id = ?";
        List<MessageMutation> rows = jdbcTemplate.query(sql, mutationRowMapper, mutationId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public MessageMutation upsertMutation(MessageMutation mutation) {
        if (mutation == null || mutation.getId() == null || mutation.getId().isBlank()) {
            throw new IllegalArgumentException("MessageMutation requires non-blank id");
        }
        Timestamp createdAt = Timestamp.from(
                mutation.getCreatedAt() == null ? Instant.now() : mutation.getCreatedAt());
        jdbcTemplate.update(
                dialect.insertMutationIgnoreSql(),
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
                createdAt);
        return findMutationById(mutation.getId());
    }

    @Override
    public List<MessageMutation> findMutationsAfter(
            String conversationId,
            Instant afterCreatedAt,
            String afterMutationId,
            int limit) {
        if (conversationId == null || conversationId.isBlank() || afterCreatedAt == null || limit <= 0) {
            return List.of();
        }
        Timestamp cursorTime = Timestamp.from(afterCreatedAt);
        String cursorId = afterMutationId == null ? "" : afterMutationId;
        String sql = SQL_SELECT_MUTATION_COLUMNS
                + "WHERE conversation_id = ? AND (created_at > ? OR (created_at = ? AND mutation_id > ?)) "
                + "ORDER BY created_at ASC, mutation_id ASC LIMIT ?";
        return jdbcTemplate.query(sql, mutationRowMapper, conversationId, cursorTime, cursorTime, cursorId, limit);
    }

    private MessageSlot mapSlot(ResultSet rs, int rowNum) throws SQLException {
        MessageSlot slot = new MessageSlot();
        slot.setSeq(getNullableLong(rs, "seq"));
        slot.setClientMsgId(rs.getString("client_msg_id"));
        slot.setServerMsgId(rs.getString("server_msg_id"));
        slot.setSenderId(rs.getString("sender_id"));
        slot.setSenderName(rs.getString("sender_name"));
        slot.setReceiverId(rs.getString("receiver_id"));
        slot.setGroupId(rs.getString("group_id"));
        slot.setSessionType(getNullableInt(rs, "session_type"));
        slot.setContentType(getNullableInt(rs, "content_type"));
        slot.setContent(rs.getBytes("content"));
        slot.setSendTime(getNullableLong(rs, "send_time"));
        slot.setCreateTime(getNullableLong(rs, "create_time"));
        slot.setStatus(getNullableInt(rs, "status"));
        slot.setPlatformType(getNullableInt(rs, "platform_type"));
        slot.setUniqueId(rs.getString("unique_id"));
        slot.setSource(getNullableInt(rs, "source"));
        slot.setOptions(readOptions(rs.getString("options_json")));
        slot.setAttributes(readAttributes(rs.getString("attributes_json")));
        return slot;
    }

    private MessageIdMapping mapMapping(ResultSet rs, int rowNum) throws SQLException {
        MessageIdMapping mapping = new MessageIdMapping();
        mapping.setId(rs.getString("mapping_id"));
        mapping.setConversationId(rs.getString("conversation_id"));
        mapping.setClientMsgId(rs.getString("client_msg_id"));
        mapping.setServerMsgId(rs.getString("server_msg_id"));
        mapping.setSeq(getNullableLong(rs, "seq"));
        mapping.setSenderId(rs.getString("sender_id"));
        mapping.setSendTime(getNullableLong(rs, "send_time"));
        Timestamp createdAt = rs.getTimestamp("created_at");
        mapping.setCreatedAt(createdAt == null ? null : createdAt.toInstant());
        return mapping;
    }

    private AttachmentMetadata mapAttachment(ResultSet rs, int rowNum) throws SQLException {
        AttachmentMetadata metadata = new AttachmentMetadata();
        metadata.setId(rs.getString("attachment_id"));
        metadata.setConversationId(rs.getString("conversation_id"));
        metadata.setServerMsgId(rs.getString("server_msg_id"));
        metadata.setClientMsgId(rs.getString("client_msg_id"));
        metadata.setSeq(getNullableLong(rs, "seq"));
        metadata.setSenderId(rs.getString("sender_id"));
        metadata.setContentType(getNullableInt(rs, "content_type"));
        metadata.setSendTime(getNullableLong(rs, "send_time"));
        Timestamp createdAt = rs.getTimestamp("created_at");
        metadata.setCreatedAt(createdAt == null ? null : createdAt.toInstant());
        return metadata;
    }

    private MessageMutation mapMutation(ResultSet rs, int rowNum) throws SQLException {
        MessageMutation mutation = new MessageMutation();
        mutation.setId(rs.getString("mutation_id"));
        mutation.setServerMsgId(rs.getString("server_msg_id"));
        mutation.setConversationId(rs.getString("conversation_id"));
        mutation.setMutationType(getNullableInt(rs, "mutation_type"));
        mutation.setOperatorUserId(rs.getString("operator_user_id"));
        mutation.setOperatorName(rs.getString("operator_name"));
        mutation.setTargetSenderId(rs.getString("target_sender_id"));
        mutation.setTargetSenderName(rs.getString("target_sender_name"));
        mutation.setReason(rs.getString("reason"));
        mutation.setMutationVersion(getNullableLong(rs, "mutation_version"));
        Timestamp createdAt = rs.getTimestamp("created_at");
        mutation.setCreatedAt(createdAt == null ? null : createdAt.toInstant());
        return mutation;
    }

    private String extractAttachmentId(byte[] content) {
        try {
            String id = content == null ? null : objectMapper.readTree(content).path("attachmentId").asText(null);
            return id == null || id.isBlank() ? null : id;
        } catch (Exception ignored) {
            return null;
        }
    }

    private String writeJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to serialize history JSON field", e);
        }
    }

    private MessageOptions readOptions(String json) {
        if (json == null || json.isBlank()) {
            return new MessageOptions();
        }
        try {
            MessageOptions options = objectMapper.readValue(json, MessageOptions.class);
            return options == null ? new MessageOptions() : options;
        } catch (Exception ignored) {
            return new MessageOptions();
        }
    }

    private Map<String, String> readAttributes(String json) {
        if (json == null || json.isBlank()) {
            return new HashMap<>();
        }
        try {
            Map<String, String> attrs = objectMapper.readValue(json, STRING_MAP_TYPE);
            return attrs == null ? new HashMap<>() : new HashMap<>(attrs);
        } catch (Exception ignored) {
            return new HashMap<>();
        }
    }

    private static void setNullableInt(PreparedStatement ps, int index, Integer value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.INTEGER);
        } else {
            ps.setInt(index, value);
        }
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    private static Integer getNullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static Long getNullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    private static <T> List<List<T>> chunked(Collection<T> items) {
        List<T> list = new ArrayList<>(items);
        List<List<T>> chunks = new ArrayList<>();
        for (int i = 0; i < list.size(); i += IN_CLAUSE_CHUNK_SIZE) {
            chunks.add(list.subList(i, Math.min(list.size(), i + IN_CLAUSE_CHUNK_SIZE)));
        }
        return chunks;
    }

    private record PendingMessage(
            String conversationId,
            String mappingId,
            String attachmentId,
            Message message) {
    }
}
