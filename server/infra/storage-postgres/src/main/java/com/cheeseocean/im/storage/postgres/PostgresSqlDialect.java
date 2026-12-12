package com.cheeseocean.im.storage.postgres;

import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcProperties;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.zaxxer.hikari.HikariConfig;

/**
 * PostgreSQL SQL 方言实现。
 *
 * @author xxxcrel
 */
public final class PostgresSqlDialect implements SqlDialect {

    public static final PostgresSqlDialect INSTANCE = new PostgresSqlDialect();

    private static final String INSERT_HISTORY_IGNORE = """
            INSERT INTO im_message_history (
                conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_name,
                receiver_id, group_id, session_type, content_type, content, send_time, create_time,
                status, platform_type, unique_id, source, need_unread_count, options_json, attributes_json, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_ATTACHMENT_IGNORE = """
            INSERT INTO im_attachment_metadata (
                attachment_id, conversation_id, server_msg_id, client_msg_id,
                seq, sender_id, content_type, send_time, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_MAPPING_IGNORE = """
            INSERT INTO im_message_id_mapping (
                mapping_id, conversation_id, sender_id, client_msg_id,
                server_msg_id, seq, send_time, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_MUTATION_IGNORE = """
            INSERT INTO im_message_mutation (
                mutation_id, server_msg_id, conversation_id, mutation_type,
                operator_user_id, operator_name, target_sender_id, target_sender_name,
                reason, mutation_version, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_USER_IGNORE = """
            INSERT INTO im_user (
                user_id, nickname, avatar_url, ex, app_manager_level, receive_opt, create_time
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_USER_SECURITY_STATE_IGNORE = """
            INSERT INTO im_user_security_state (
                user_id, token_version, banned, revoked_before_ms, updated_at
            ) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_BLACKLIST_IGNORE = """
            INSERT INTO im_blacklist (
                owner_user_id, block_user_id, add_source, operator_user_id, ex, created_at
            ) VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_FRIENDSHIP_IGNORE = """
            INSERT INTO im_friendship (
                owner_user_id, friend_user_id, remark, add_source, operator_user_id, is_pinned, ex, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_FRIEND_REQUEST_IGNORE = """
            INSERT INTO im_friend_request (
                from_user_id, to_user_id, handle_result, req_msg, handler_user_id,
                handle_msg, handle_time, ex, create_time, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_GROUP_IGNORE = """
            INSERT INTO im_group (
                group_id, group_name, notification, introduction, avatar_url, ex, status,
                creator_user_id, group_type, need_verification, look_member_info, apply_member_friend,
                notification_update_time, notification_user_id, membership_version, create_time
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_GROUP_REQUEST_IGNORE = """
            INSERT INTO im_group_request (
                user_id, group_id, handle_result, req_msg, handled_msg, handle_user_id,
                handled_time, join_source, inviter_user_id, ex, req_time
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_CONVERSATION_SEQUENCE_IGNORE = """
            INSERT INTO im_conversation_sequence (conversation_id, max_seq, min_seq)
            VALUES (?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_DLT_AUDIT_IGNORE = """
            INSERT INTO im_dlt_redrive_audit (
                operation_id, source_topic, dlt_topic, partition_id, dlt_offset,
                checksum, operator_id, reason, status, owner_token, generation,
                lease_until, created_at, completed_at, failed_at, error
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_GROUP_MEMBER_IGNORE = """
            INSERT INTO im_group_member (
                group_id, user_id, nickname, avatar_url, role_level, join_source,
                inviter_user_id, operator_user_id, mute_end_time, ex, join_time
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_GROUP_MEMBER_EPOCH_IGNORE = """
            INSERT INTO im_group_member_epoch (
                epoch_id, group_id, user_id, joined_version, left_version_exclusive
            ) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_USER_CONVERSATION_IGNORE = """
            INSERT INTO im_user_conversation (
                owner_user_id, conversation_id, conversation_type, target_id, receive_opt,
                unread_count, pinned, attached_info, group_at_type, auto_cleanup,
                auto_cleanup_cycle, latest_cleanup_time, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_DELIVERY_PREFERENCE_IGNORE = """
            INSERT INTO im_conversation_delivery_preference (
                conversation_id, owner_user_id, receive_option, updated_at
            ) VALUES (?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_SYNC_POINT_IGNORE = """
            INSERT INTO im_user_conversation_sync_point (
                user_id, conversation_id, read_seq, max_seq, min_seq
            ) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_DEVICE_DELIVERY_IGNORE = """
            INSERT INTO im_device_conversation_delivery (
                user_id, device_id, conversation_id, delivered_seq
            ) VALUES (?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_GROUP_FANOUT_JOB_IGNORE = """
            INSERT INTO im_group_fanout_job (
                job_id, status, owner_token, generation, lease_until,
                membership_version, joined_version, cursor_user_id, cursor_epoch_id,
                completed_at, expire_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_VERSION_CURSOR_IGNORE = """
            INSERT INTO im_conversation_version_cursor (
                owner_user_id, version_id, version, updated_at
            ) VALUES (?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_VERSION_LOG_IGNORE = """
            INSERT INTO im_conversation_version_log (
                log_id, owner_user_id, version_id, version, conversation_id,
                operation, idempotency_key, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_CONTROL_EVENT_CURSOR_IGNORE = """
            INSERT INTO im_control_event_cursor (cursor_id, cursor_val)
            VALUES (?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_CONTROL_EVENT_IGNORE = """
            INSERT INTO im_control_event (
                event_id, cursor_val, cursor_shard, conversation_id, type_code,
                payload, delivery_state_code, delivery_attempt, claim_token,
                created_at, expires_at, claim_expires_at, delivered_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_CONTROL_EVENT_TARGET_IGNORE = """
            INSERT INTO im_control_event_target (target_user_id, cursor_val, event_id)
            VALUES (?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private PostgresSqlDialect() {
    }

    @Override
    public StorageEngineType engineType() {
        return StorageEngineType.POSTGRES;
    }

    @Override
    public String defaultDriverClassName() {
        return "org.postgresql.Driver";
    }

    @Override
    public String historySchemaLocation() {
        return "schema-history-postgres.sql";
    }

    @Override
    public String businessSchemaLocation() {
        return "schema-business-postgres.sql";
    }

    @Override
    public String insertHistoryIgnoreSql() {
        return INSERT_HISTORY_IGNORE;
    }

    @Override
    public String insertAttachmentIgnoreSql() {
        return INSERT_ATTACHMENT_IGNORE;
    }

    @Override
    public String insertMappingIgnoreSql() {
        return INSERT_MAPPING_IGNORE;
    }

    @Override
    public String insertMutationIgnoreSql() {
        return INSERT_MUTATION_IGNORE;
    }

    @Override
    public String insertUserIgnoreSql() {
        return INSERT_USER_IGNORE;
    }

    @Override
    public String insertUserSecurityStateIgnoreSql() {
        return INSERT_USER_SECURITY_STATE_IGNORE;
    }

    @Override
    public String insertBlacklistIgnoreSql() {
        return INSERT_BLACKLIST_IGNORE;
    }

    @Override
    public String insertFriendshipIgnoreSql() {
        return INSERT_FRIENDSHIP_IGNORE;
    }

    @Override
    public String insertFriendRequestIgnoreSql() {
        return INSERT_FRIEND_REQUEST_IGNORE;
    }

    @Override
    public String insertGroupIgnoreSql() {
        return INSERT_GROUP_IGNORE;
    }

    @Override
    public String insertGroupRequestIgnoreSql() {
        return INSERT_GROUP_REQUEST_IGNORE;
    }

    @Override
    public String insertConversationSequenceIgnoreSql() {
        return INSERT_CONVERSATION_SEQUENCE_IGNORE;
    }

    @Override
    public String insertDltAuditIgnoreSql() {
        return INSERT_DLT_AUDIT_IGNORE;
    }

    @Override
    public String insertGroupMemberIgnoreSql() {
        return INSERT_GROUP_MEMBER_IGNORE;
    }

    @Override
    public String insertGroupMemberEpochIgnoreSql() {
        return INSERT_GROUP_MEMBER_EPOCH_IGNORE;
    }

    @Override
    public String insertUserConversationIgnoreSql() {
        return INSERT_USER_CONVERSATION_IGNORE;
    }

    @Override
    public String insertDeliveryPreferenceIgnoreSql() {
        return INSERT_DELIVERY_PREFERENCE_IGNORE;
    }

    @Override
    public String insertSyncPointIgnoreSql() {
        return INSERT_SYNC_POINT_IGNORE;
    }

    @Override
    public String insertDeviceDeliveryIgnoreSql() {
        return INSERT_DEVICE_DELIVERY_IGNORE;
    }

    @Override
    public String insertGroupFanoutJobIgnoreSql() {
        return INSERT_GROUP_FANOUT_JOB_IGNORE;
    }

    @Override
    public String insertVersionCursorIgnoreSql() {
        return INSERT_VERSION_CURSOR_IGNORE;
    }

    @Override
    public String insertVersionLogIgnoreSql() {
        return INSERT_VERSION_LOG_IGNORE;
    }

    @Override
    public String insertControlEventCursorIgnoreSql() {
        return INSERT_CONTROL_EVENT_CURSOR_IGNORE;
    }

    @Override
    public String insertControlEventIgnoreSql() {
        return INSERT_CONTROL_EVENT_IGNORE;
    }

    @Override
    public String insertControlEventTargetIgnoreSql() {
        return INSERT_CONTROL_EVENT_TARGET_IGNORE;
    }

    @Override
    public void configureDataSource(HikariConfig config, StorageJdbcProperties properties) {
        if (properties.isRewriteBatchedInserts()) {
            config.addDataSourceProperty("reWriteBatchedInserts", "true");
        }
    }
}
