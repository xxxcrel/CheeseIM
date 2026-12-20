-- CheeseIM 业务存储 MySQL 8.0+ 建表与索引脚本（用户、社交、群、会话、热点水位、扇出任务、控制事件与 DLT 审计）。
-- 用法：mysql -h "$MYSQL_HOST" -u "$MYSQL_USER" -p "$MYSQL_DB" < distro/mysql/schema-business.sql

CREATE TABLE IF NOT EXISTS im_user (
    user_id           VARCHAR(128) NOT NULL,
    nickname          VARCHAR(256),
    avatar_url        VARCHAR(512),
    ex                TEXT,
    app_manager_level INT          NOT NULL DEFAULT 0,
    receive_opt       INT          NOT NULL DEFAULT 0,
    create_time       BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id),
    KEY idx_im_user_level_create (app_manager_level, create_time DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_user_security_state (
    user_id           VARCHAR(128) NOT NULL,
    token_version     BIGINT       NOT NULL DEFAULT 1,
    banned            BOOLEAN      NOT NULL DEFAULT FALSE,
    revoked_before_ms BIGINT,
    updated_at        BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_blacklist (
    owner_user_id    VARCHAR(128) NOT NULL,
    block_user_id    VARCHAR(128) NOT NULL,
    add_source       INT          NOT NULL DEFAULT 0,
    operator_user_id VARCHAR(128),
    ex               TEXT,
    created_at       BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (owner_user_id, block_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_friendship (
    owner_user_id    VARCHAR(128) NOT NULL,
    friend_user_id   VARCHAR(128) NOT NULL,
    remark           VARCHAR(256),
    add_source       INT          NOT NULL DEFAULT 0,
    operator_user_id VARCHAR(128),
    is_pinned        BOOLEAN      NOT NULL DEFAULT FALSE,
    ex               TEXT,
    created_at       BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (owner_user_id, friend_user_id),
    KEY idx_im_friendship_owner_pinned_created (owner_user_id, is_pinned DESC, created_at DESC),
    KEY idx_im_friendship_friend (friend_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_friend_request (
    from_user_id    VARCHAR(128) NOT NULL,
    to_user_id      VARCHAR(128) NOT NULL,
    handle_result   INT          NOT NULL DEFAULT 0,
    req_msg         VARCHAR(512),
    handler_user_id VARCHAR(128),
    handle_msg      VARCHAR(512),
    handle_time     BIGINT       NOT NULL DEFAULT 0,
    ex              TEXT,
    create_time     BIGINT       NOT NULL DEFAULT 0,
    updated_at      BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (from_user_id, to_user_id),
    KEY idx_im_friend_request_incoming (to_user_id, handle_result, updated_at DESC),
    KEY idx_im_friend_request_outgoing (from_user_id, handle_result, updated_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_group (
    group_id                 VARCHAR(128) NOT NULL,
    group_name               VARCHAR(256),
    notification             TEXT,
    introduction             TEXT,
    avatar_url               VARCHAR(512),
    ex                       TEXT,
    status                   INT          NOT NULL DEFAULT 0,
    creator_user_id          VARCHAR(128),
    group_type               INT          NOT NULL DEFAULT 0,
    need_verification        INT          NOT NULL DEFAULT 0,
    look_member_info         INT          NOT NULL DEFAULT 0,
    apply_member_friend      INT          NOT NULL DEFAULT 0,
    notification_update_time BIGINT       NOT NULL DEFAULT 0,
    notification_user_id     VARCHAR(128),
    membership_version       BIGINT       NOT NULL DEFAULT 0,
    create_time              BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (group_id),
    KEY idx_im_group_status_create (status, create_time DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_group_request (
    user_id         VARCHAR(128) NOT NULL,
    group_id        VARCHAR(128) NOT NULL,
    handle_result   INT          NOT NULL DEFAULT 0,
    req_msg         VARCHAR(512),
    handled_msg     VARCHAR(512),
    handle_user_id  VARCHAR(128),
    handled_time    BIGINT       NOT NULL DEFAULT 0,
    join_source     INT          NOT NULL DEFAULT 0,
    inviter_user_id VARCHAR(128),
    ex              TEXT,
    req_time        BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, group_id),
    KEY idx_im_group_request_group_pending (group_id, handle_result, req_time DESC),
    KEY idx_im_group_request_user_req (user_id, req_time DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_conversation_sequence (
    conversation_id VARCHAR(128) NOT NULL,
    max_seq         BIGINT       NOT NULL DEFAULT 0,
    min_seq         BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (conversation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_dlt_redrive_audit (
    operation_id VARCHAR(128) NOT NULL,
    source_topic VARCHAR(128) NOT NULL,
    dlt_topic    VARCHAR(160) NOT NULL,
    partition_id INT          NOT NULL,
    dlt_offset   BIGINT       NOT NULL,
    checksum     VARCHAR(128) NOT NULL,
    operator_id  VARCHAR(128) NOT NULL,
    reason       VARCHAR(512),
    status       INT          NOT NULL,
    owner_token  VARCHAR(128),
    generation   BIGINT       NOT NULL DEFAULT 0,
    lease_until  BIGINT       NOT NULL DEFAULT 0,
    created_at   BIGINT       NOT NULL DEFAULT 0,
    completed_at BIGINT       NOT NULL DEFAULT 0,
    failed_at    BIGINT       NOT NULL DEFAULT 0,
    error        VARCHAR(512),
    PRIMARY KEY (operation_id),
    KEY idx_im_dlt_audit_record_created (dlt_topic, partition_id, dlt_offset, created_at),
    KEY idx_im_dlt_audit_status_lease (status, lease_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- ==================== 群成员、会话、同步水位、扇出任务与控制事件 ====================

CREATE TABLE IF NOT EXISTS im_group_member (
    group_id         VARCHAR(128) NOT NULL,
    user_id          VARCHAR(128) NOT NULL,
    nickname         VARCHAR(256),
    avatar_url       VARCHAR(512),
    role_level       INT          NOT NULL DEFAULT 1,
    join_source      INT          NOT NULL DEFAULT 0,
    inviter_user_id  VARCHAR(128),
    operator_user_id VARCHAR(128),
    mute_end_time    BIGINT       NOT NULL DEFAULT 0,
    ex               TEXT,
    join_time        BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (group_id, user_id),
    KEY idx_im_group_member_group_role_join (group_id, role_level DESC, join_time ASC),
    KEY idx_im_group_member_user_role_join (user_id, role_level DESC, join_time ASC),
    KEY idx_im_group_member_user_group (user_id, group_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_group_member_epoch (
    epoch_id               VARCHAR(256) NOT NULL,
    group_id               VARCHAR(128) NOT NULL,
    user_id                VARCHAR(128) NOT NULL,
    joined_version         BIGINT       NOT NULL,
    left_version_exclusive BIGINT       NOT NULL,
    PRIMARY KEY (epoch_id),
    UNIQUE KEY uk_im_group_epoch_joined (group_id, user_id, joined_version),
    UNIQUE KEY uk_im_group_epoch_active (group_id, user_id, left_version_exclusive),
    KEY idx_im_group_epoch_snapshot (group_id, joined_version, user_id, epoch_id, left_version_exclusive)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_user_conversation (
    owner_user_id       VARCHAR(128) NOT NULL,
    conversation_id     VARCHAR(128) NOT NULL,
    conversation_type   INT          NOT NULL DEFAULT 0,
    target_id           VARCHAR(128),
    receive_opt         INT          NOT NULL DEFAULT 0,
    unread_count        INT          NOT NULL DEFAULT 0,
    pinned              BOOLEAN      NOT NULL DEFAULT FALSE,
    attached_info       TEXT,
    group_at_type       INT          NOT NULL DEFAULT 0,
    auto_cleanup        BOOLEAN      NOT NULL DEFAULT FALSE,
    auto_cleanup_cycle  BIGINT       NOT NULL DEFAULT 0,
    latest_cleanup_time BIGINT       NOT NULL DEFAULT 0,
    created_at          BIGINT       NOT NULL DEFAULT 0,
    updated_at          BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (owner_user_id, conversation_id),
    KEY idx_im_user_conv_owner_updated (owner_user_id, updated_at DESC),
    KEY idx_im_user_conv_owner_pinned_updated (owner_user_id, pinned DESC, updated_at DESC),
    KEY idx_im_user_conv_conv_owner (conversation_id, owner_user_id),
    KEY idx_im_user_conv_owner_opt_updated (owner_user_id, receive_opt, updated_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_conversation_delivery_preference (
    conversation_id VARCHAR(128) NOT NULL,
    owner_user_id   VARCHAR(128) NOT NULL,
    receive_option  INT          NOT NULL,
    updated_at      BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (conversation_id, owner_user_id),
    KEY idx_im_conv_pref_conv_opt (conversation_id, receive_option, owner_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_user_conversation_sync_point (
    user_id         VARCHAR(128) NOT NULL,
    conversation_id VARCHAR(128) NOT NULL,
    read_seq        BIGINT       NOT NULL DEFAULT 0,
    max_seq         BIGINT       NOT NULL DEFAULT 0,
    min_seq         BIGINT       NOT NULL DEFAULT 0,
    deleted_seq     BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, conversation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_device_conversation_delivery (
    user_id         VARCHAR(128) NOT NULL,
    device_id       VARCHAR(128) NOT NULL,
    conversation_id VARCHAR(128) NOT NULL,
    delivered_seq   BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, device_id, conversation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_group_fanout_job (
    job_id             VARCHAR(256) NOT NULL,
    status             INT          NOT NULL,
    owner_token        VARCHAR(128),
    generation         BIGINT       NOT NULL DEFAULT 0,
    lease_until        BIGINT       NOT NULL DEFAULT 0,
    membership_version BIGINT       NOT NULL DEFAULT 0,
    joined_version     BIGINT       NOT NULL,
    cursor_user_id     VARCHAR(128) NOT NULL DEFAULT '',
    cursor_epoch_id    VARCHAR(256) NOT NULL DEFAULT '',
    completed_at       BIGINT       NOT NULL DEFAULT 0,
    expire_at          BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (job_id),
    KEY idx_im_fanout_job_status_lease (status, lease_until),
    KEY idx_im_fanout_job_status_expire (status, expire_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_conversation_version_cursor (
    owner_user_id VARCHAR(128) NOT NULL,
    version_id    VARCHAR(64)  NOT NULL,
    version       BIGINT       NOT NULL DEFAULT 0,
    updated_at    BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (owner_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_conversation_version_log (
    log_id          VARCHAR(256) NOT NULL,
    owner_user_id   VARCHAR(128) NOT NULL,
    version_id      VARCHAR(64)  NOT NULL,
    version         BIGINT       NOT NULL,
    conversation_id VARCHAR(128) NOT NULL,
    operation       VARCHAR(32)  NOT NULL,
    idempotency_key VARCHAR(256),
    created_at      BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (log_id),
    UNIQUE KEY uk_im_conv_ver_log_idem (owner_user_id, idempotency_key),
    UNIQUE KEY uk_im_conv_ver_log_owner_vid_ver (owner_user_id, version_id, version),
    KEY idx_im_conv_ver_log_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_control_event_cursor (
    cursor_id  VARCHAR(64) NOT NULL,
    cursor_val BIGINT      NOT NULL DEFAULT 0,
    PRIMARY KEY (cursor_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_control_event (
    event_id            VARCHAR(256) NOT NULL,
    cursor_val          BIGINT       NOT NULL,
    cursor_shard        INT          NOT NULL,
    conversation_id     VARCHAR(128) NOT NULL,
    type_code           INT          NOT NULL,
    payload             TEXT,
    delivery_state_code INT          NOT NULL,
    delivery_attempt    INT          NOT NULL DEFAULT 0,
    claim_token         VARCHAR(64),
    created_at          BIGINT       NOT NULL DEFAULT 0,
    expires_at          BIGINT       NOT NULL DEFAULT 0,
    claim_expires_at    BIGINT       NOT NULL DEFAULT 0,
    delivered_at        BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (event_id),
    KEY idx_im_ctrl_evt_pending_shard (cursor_shard, delivery_state_code, cursor_val, expires_at),
    KEY idx_im_ctrl_evt_state_shard_cursor (delivery_state_code, cursor_shard, cursor_val, expires_at),
    KEY idx_im_ctrl_evt_claim_exp_shard (cursor_shard, delivery_state_code, claim_expires_at, cursor_val),
    KEY idx_im_ctrl_evt_expires (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_control_event_target (
    target_user_id VARCHAR(128) NOT NULL,
    cursor_val     BIGINT       NOT NULL,
    event_id       VARCHAR(256) NOT NULL,
    PRIMARY KEY (target_user_id, event_id),
    KEY idx_im_ctrl_evt_target_cursor (target_user_id, cursor_val, event_id),
    KEY idx_im_ctrl_evt_target_event (event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_media_object (
    media_id        VARCHAR(128) NOT NULL,
    tenant_id       VARCHAR(64)  NOT NULL DEFAULT 'default',
    owner_id        VARCHAR(128) NOT NULL,
    media_type      VARCHAR(32)  NOT NULL,
    file_name       VARCHAR(512),
    mime_type       VARCHAR(128) NOT NULL,
    file_size       BIGINT       NOT NULL DEFAULT 0,
    checksum        VARCHAR(128),
    width           INT,
    height          INT,
    duration_ms     INT,
    storage_profile VARCHAR(64)  NOT NULL,
    bucket          VARCHAR(128) NOT NULL,
    object_key      VARCHAR(512) NOT NULL,
    status          VARCHAR(32)  NOT NULL,
    created_at      BIGINT       NOT NULL DEFAULT 0,
    updated_at      BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (media_id),
    KEY idx_im_media_object_tenant_owner_created (tenant_id, owner_id, created_at),
    KEY idx_im_media_object_status_updated (status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_media_upload_session (
    upload_id          VARCHAR(128) NOT NULL,
    media_id           VARCHAR(128) NOT NULL,
    tenant_id          VARCHAR(64)  NOT NULL DEFAULT 'default',
    owner_id           VARCHAR(128) NOT NULL,
    provider_upload_id VARCHAR(256),
    upload_mode        VARCHAR(32)  NOT NULL,
    expected_size      BIGINT       NOT NULL DEFAULT 0,
    expected_checksum  VARCHAR(128),
    part_size          BIGINT       NOT NULL DEFAULT 0,
    status             VARCHAR(32)  NOT NULL,
    expires_at         BIGINT       NOT NULL DEFAULT 0,
    created_at         BIGINT       NOT NULL DEFAULT 0,
    updated_at         BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (upload_id),
    UNIQUE KEY uq_im_media_upload_session_media (media_id),
    KEY idx_im_media_upload_status_expires (status, expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_media_variant (
    variant_id      VARCHAR(128) NOT NULL,
    media_id        VARCHAR(128) NOT NULL,
    tenant_id       VARCHAR(64)  NOT NULL DEFAULT 'default',
    variant_type    VARCHAR(32)  NOT NULL,
    storage_profile VARCHAR(64)  NOT NULL,
    bucket          VARCHAR(128) NOT NULL,
    object_key      VARCHAR(512) NOT NULL,
    mime_type       VARCHAR(128) NOT NULL,
    file_size       BIGINT       NOT NULL DEFAULT 0,
    width           INT,
    height          INT,
    status          VARCHAR(32)  NOT NULL,
    created_at      BIGINT       NOT NULL DEFAULT 0,
    updated_at      BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (variant_id),
    UNIQUE KEY uq_im_media_variant_media_type (media_id, variant_type),
    KEY idx_im_media_variant_media_status (media_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_media_task (
    task_id          VARCHAR(128) NOT NULL,
    media_id         VARCHAR(128) NOT NULL,
    tenant_id        VARCHAR(64)  NOT NULL DEFAULT 'default',
    task_type        VARCHAR(64)  NOT NULL,
    status           VARCHAR(32)  NOT NULL,
    retry_count      INT          NOT NULL DEFAULT 0,
    max_retries      INT          NOT NULL DEFAULT 5,
    next_retry_at    BIGINT       NOT NULL DEFAULT 0,
    lease_owner      VARCHAR(128),
    lease_expires_at BIGINT       NOT NULL DEFAULT 0,
    last_error       VARCHAR(1024),
    created_at       BIGINT       NOT NULL DEFAULT 0,
    updated_at       BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (task_id),
    UNIQUE KEY uq_im_media_task_media_type (media_id, task_type),
    KEY idx_im_media_task_status_next_retry (status, next_retry_at),
    KEY idx_im_media_task_status_lease (status, lease_expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
