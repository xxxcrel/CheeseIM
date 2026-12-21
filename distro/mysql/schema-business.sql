-- CheeseIM 业务存储 MySQL 8.0+ 建表与索引脚本（用户、社交、群、会话、热点水位、扇出任务、控制事件与 DLT 审计）。
-- 用法：mysql -h "$MYSQL_HOST" -u "$MYSQL_USER" -p "$MYSQL_DB" < distro/mysql/schema-business.sql

CREATE TABLE IF NOT EXISTS im_user (
    user_id           VARCHAR(128) NOT NULL COMMENT '用户ID',
    nickname          VARCHAR(256) COMMENT '昵称',
    avatar_url        VARCHAR(512) COMMENT '头像地址',
    ex                TEXT COMMENT '扩展信息',
    app_manager_level INT          NOT NULL DEFAULT 0 COMMENT '应用管理级别',
    receive_opt       INT          NOT NULL DEFAULT 0 COMMENT '全局消息接收选项',
    create_time       BIGINT       NOT NULL DEFAULT 0 COMMENT '注册时间',
    PRIMARY KEY (user_id),
    KEY idx_im_user_level_create (app_manager_level, create_time DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户资料';

CREATE TABLE IF NOT EXISTS im_user_security_state (
    user_id           VARCHAR(128) NOT NULL COMMENT '用户ID',
    token_version     BIGINT       NOT NULL DEFAULT 1 COMMENT '令牌版本',
    banned            BOOLEAN      NOT NULL DEFAULT FALSE COMMENT '是否封禁',
    revoked_before_ms BIGINT COMMENT '此时间前签发的令牌失效（毫秒）',
    updated_at        BIGINT       NOT NULL DEFAULT 0 COMMENT '更新时间',
    PRIMARY KEY (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户登录与封禁状态';

CREATE TABLE IF NOT EXISTS im_blacklist (
    owner_user_id    VARCHAR(128) NOT NULL COMMENT '所属用户ID',
    block_user_id    VARCHAR(128) NOT NULL COMMENT '被拉黑用户ID',
    add_source       INT          NOT NULL DEFAULT 0 COMMENT '添加来源',
    operator_user_id VARCHAR(128) COMMENT '操作人ID',
    ex               TEXT COMMENT '扩展信息',
    created_at       BIGINT       NOT NULL DEFAULT 0 COMMENT '拉黑时间',
    PRIMARY KEY (owner_user_id, block_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户黑名单';

CREATE TABLE IF NOT EXISTS im_friendship (
    owner_user_id    VARCHAR(128) NOT NULL COMMENT '所属用户ID',
    friend_user_id   VARCHAR(128) NOT NULL COMMENT '好友ID',
    remark           VARCHAR(256) COMMENT '好友备注',
    add_source       INT          NOT NULL DEFAULT 0 COMMENT '添加来源',
    operator_user_id VARCHAR(128) COMMENT '操作人ID',
    is_pinned        BOOLEAN      NOT NULL DEFAULT FALSE COMMENT '是否置顶',
    ex               TEXT COMMENT '扩展信息',
    created_at       BIGINT       NOT NULL DEFAULT 0 COMMENT '添加时间',
    PRIMARY KEY (owner_user_id, friend_user_id),
    KEY idx_im_friendship_owner_pinned_created (owner_user_id, is_pinned DESC, created_at DESC),
    KEY idx_im_friendship_friend (friend_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='单向好友关系';

CREATE TABLE IF NOT EXISTS im_friend_request (
    from_user_id    VARCHAR(128) NOT NULL COMMENT '申请人ID',
    to_user_id      VARCHAR(128) NOT NULL COMMENT '接收人ID',
    handle_result   INT          NOT NULL DEFAULT 0 COMMENT '处理结果',
    req_msg         VARCHAR(512) COMMENT '申请留言',
    handler_user_id VARCHAR(128) COMMENT '处理人ID',
    handle_msg      VARCHAR(512) COMMENT '处理说明',
    handle_time     BIGINT       NOT NULL DEFAULT 0 COMMENT '处理时间',
    ex              TEXT COMMENT '扩展信息',
    create_time     BIGINT       NOT NULL DEFAULT 0 COMMENT '申请时间',
    updated_at      BIGINT       NOT NULL DEFAULT 0 COMMENT '更新时间',
    PRIMARY KEY (from_user_id, to_user_id),
    KEY idx_im_friend_request_incoming (to_user_id, handle_result, updated_at DESC),
    KEY idx_im_friend_request_outgoing (from_user_id, handle_result, updated_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='好友申请';

CREATE TABLE IF NOT EXISTS im_group (
    group_id                 VARCHAR(128) NOT NULL COMMENT '群ID',
    group_name               VARCHAR(256) COMMENT '群名称',
    notification             TEXT COMMENT '群公告',
    introduction             TEXT COMMENT '群简介',
    avatar_url               VARCHAR(512) COMMENT '群头像地址',
    ex                       TEXT COMMENT '扩展信息',
    status                   INT          NOT NULL DEFAULT 0 COMMENT '群状态',
    creator_user_id          VARCHAR(128) COMMENT '创建人ID',
    group_type               INT          NOT NULL DEFAULT 0 COMMENT '群类型',
    need_verification        INT          NOT NULL DEFAULT 0 COMMENT '入群验证方式',
    look_member_info         INT          NOT NULL DEFAULT 0 COMMENT '成员资料查看权限',
    apply_member_friend      INT          NOT NULL DEFAULT 0 COMMENT '群内加好友权限',
    notification_update_time BIGINT       NOT NULL DEFAULT 0 COMMENT '公告更新时间',
    notification_user_id     VARCHAR(128) COMMENT '公告发布人ID',
    membership_version       BIGINT       NOT NULL DEFAULT 0 COMMENT '群成员关系版本',
    create_time              BIGINT       NOT NULL DEFAULT 0 COMMENT '建群时间',
    PRIMARY KEY (group_id),
    KEY idx_im_group_status_create (status, create_time DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='群资料与成员管理策略';

CREATE TABLE IF NOT EXISTS im_group_request (
    user_id         VARCHAR(128) NOT NULL COMMENT '申请人ID',
    group_id        VARCHAR(128) NOT NULL COMMENT '群ID',
    handle_result   INT          NOT NULL DEFAULT 0 COMMENT '处理结果',
    req_msg         VARCHAR(512) COMMENT '申请留言',
    handled_msg     VARCHAR(512) COMMENT '处理说明',
    handle_user_id  VARCHAR(128) COMMENT '处理人ID',
    handled_time    BIGINT       NOT NULL DEFAULT 0 COMMENT '处理时间',
    join_source     INT          NOT NULL DEFAULT 0 COMMENT '入群来源',
    inviter_user_id VARCHAR(128) COMMENT '邀请人ID',
    ex              TEXT COMMENT '扩展信息',
    req_time        BIGINT       NOT NULL DEFAULT 0 COMMENT '申请时间',
    PRIMARY KEY (user_id, group_id),
    KEY idx_im_group_request_group_pending (group_id, handle_result, req_time DESC),
    KEY idx_im_group_request_user_req (user_id, req_time DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='入群申请';

CREATE TABLE IF NOT EXISTS im_conversation_sequence (
    conversation_id VARCHAR(128) NOT NULL COMMENT '会话ID',
    max_seq         BIGINT       NOT NULL DEFAULT 0 COMMENT '已预留号段上界',
    min_seq         BIGINT       NOT NULL DEFAULT 0 COMMENT '会话序号下界',
    PRIMARY KEY (conversation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='会话序号分配';

CREATE TABLE IF NOT EXISTS im_dlt_redrive_audit (
    operation_id VARCHAR(128) NOT NULL COMMENT '操作ID',
    source_topic VARCHAR(128) NOT NULL COMMENT '原始主题',
    dlt_topic    VARCHAR(160) NOT NULL COMMENT '死信主题',
    partition_id INT          NOT NULL COMMENT '死信分区',
    dlt_offset   BIGINT       NOT NULL COMMENT '死信偏移量',
    checksum     VARCHAR(128) NOT NULL COMMENT '消息校验值',
    operator_id  VARCHAR(128) NOT NULL COMMENT '操作人ID',
    reason       VARCHAR(512) COMMENT '重放原因',
    status       INT          NOT NULL COMMENT '重放状态',
    owner_token  VARCHAR(128) COMMENT '租约持有令牌',
    generation   BIGINT       NOT NULL DEFAULT 0 COMMENT '租约代次',
    lease_until  BIGINT       NOT NULL DEFAULT 0 COMMENT '租约到期时间',
    created_at   BIGINT       NOT NULL DEFAULT 0 COMMENT '创建时间',
    completed_at BIGINT       NOT NULL DEFAULT 0 COMMENT '完成时间',
    failed_at    BIGINT       NOT NULL DEFAULT 0 COMMENT '失败时间',
    error        VARCHAR(512) COMMENT '失败原因',
    PRIMARY KEY (operation_id),
    KEY idx_im_dlt_audit_record_created (dlt_topic, partition_id, dlt_offset, created_at),
    KEY idx_im_dlt_audit_status_lease (status, lease_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='死信重放审计';

-- ==================== 群成员、会话、同步水位、扇出任务与控制事件 ====================

CREATE TABLE IF NOT EXISTS im_group_member (
    group_id         VARCHAR(128) NOT NULL COMMENT '群ID',
    user_id          VARCHAR(128) NOT NULL COMMENT '成员ID',
    nickname         VARCHAR(256) COMMENT '群昵称',
    avatar_url       VARCHAR(512) COMMENT '成员头像地址',
    role_level       INT          NOT NULL DEFAULT 1 COMMENT '群角色级别',
    join_source      INT          NOT NULL DEFAULT 0 COMMENT '入群来源',
    inviter_user_id  VARCHAR(128) COMMENT '邀请人ID',
    operator_user_id VARCHAR(128) COMMENT '操作人ID',
    mute_end_time    BIGINT       NOT NULL DEFAULT 0 COMMENT '禁言截止时间',
    ex               TEXT COMMENT '扩展信息',
    join_time        BIGINT       NOT NULL DEFAULT 0 COMMENT '入群时间',
    PRIMARY KEY (group_id, user_id),
    KEY idx_im_group_member_group_role_join (group_id, role_level DESC, join_time ASC),
    KEY idx_im_group_member_user_role_join (user_id, role_level DESC, join_time ASC),
    KEY idx_im_group_member_user_group (user_id, group_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='当前群成员';

CREATE TABLE IF NOT EXISTS im_group_member_epoch (
    epoch_id               VARCHAR(256) NOT NULL COMMENT '成员资格记录ID',
    group_id               VARCHAR(128) NOT NULL COMMENT '群ID',
    user_id                VARCHAR(128) NOT NULL COMMENT '成员ID',
    joined_version         BIGINT       NOT NULL COMMENT '入群版本（含）',
    left_version_exclusive BIGINT       NOT NULL COMMENT '离群版本（不含）',
    PRIMARY KEY (epoch_id),
    UNIQUE KEY uk_im_group_epoch_joined (group_id, user_id, joined_version),
    UNIQUE KEY uk_im_group_epoch_active (group_id, user_id, left_version_exclusive),
    KEY idx_im_group_epoch_snapshot (group_id, joined_version, user_id, epoch_id, left_version_exclusive)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='群成员资格的有效版本区间';

CREATE TABLE IF NOT EXISTS im_user_conversation (
    owner_user_id       VARCHAR(128) NOT NULL COMMENT '所属用户ID',
    conversation_id     VARCHAR(128) NOT NULL COMMENT '会话ID',
    conversation_type   INT          NOT NULL DEFAULT 0 COMMENT '会话类型',
    target_id           VARCHAR(128) COMMENT '会话对象ID',
    receive_opt         INT          NOT NULL DEFAULT 0 COMMENT '消息接收选项',
    unread_count        INT          NOT NULL DEFAULT 0 COMMENT '未读数',
    pinned              BOOLEAN      NOT NULL DEFAULT FALSE COMMENT '是否置顶',
    attached_info       TEXT COMMENT '附加信息',
    group_at_type       INT          NOT NULL DEFAULT 0 COMMENT '群内提及类型',
    auto_cleanup        BOOLEAN      NOT NULL DEFAULT FALSE COMMENT '是否自动清理',
    auto_cleanup_cycle  BIGINT       NOT NULL DEFAULT 0 COMMENT '自动清理周期',
    latest_cleanup_time BIGINT       NOT NULL DEFAULT 0 COMMENT '最近清理时间',
    created_at          BIGINT       NOT NULL DEFAULT 0 COMMENT '创建时间',
    updated_at          BIGINT       NOT NULL DEFAULT 0 COMMENT '更新时间',
    PRIMARY KEY (owner_user_id, conversation_id),
    KEY idx_im_user_conv_owner_updated (owner_user_id, updated_at DESC),
    KEY idx_im_user_conv_owner_pinned_updated (owner_user_id, pinned DESC, updated_at DESC),
    KEY idx_im_user_conv_conv_owner (conversation_id, owner_user_id),
    KEY idx_im_user_conv_owner_opt_updated (owner_user_id, receive_opt, updated_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户会话视图与个性化设置';

CREATE TABLE IF NOT EXISTS im_conversation_delivery_preference (
    conversation_id VARCHAR(128) NOT NULL COMMENT '会话ID',
    owner_user_id   VARCHAR(128) NOT NULL COMMENT '所属用户ID',
    receive_option  INT          NOT NULL COMMENT '消息接收选项',
    updated_at      BIGINT       NOT NULL DEFAULT 0 COMMENT '更新时间',
    PRIMARY KEY (conversation_id, owner_user_id),
    KEY idx_im_conv_pref_conv_opt (conversation_id, receive_option, owner_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户会话投递偏好';

CREATE TABLE IF NOT EXISTS im_user_conversation_sync_point (
    user_id         VARCHAR(128) NOT NULL COMMENT '用户ID',
    conversation_id VARCHAR(128) NOT NULL COMMENT '会话ID',
    read_seq        BIGINT       NOT NULL DEFAULT 0 COMMENT '已读至此序号',
    max_seq         BIGINT       NOT NULL DEFAULT 0 COMMENT '用户已知最高消息序号',
    min_seq         BIGINT       NOT NULL DEFAULT 0 COMMENT '历史清空至此序号（含）',
    deleted_seq     BIGINT       NOT NULL DEFAULT 0 COMMENT '删除会话时的个人消息序号',
    PRIMARY KEY (user_id, conversation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户会话同步进度';

CREATE TABLE IF NOT EXISTS im_conversation_view_repair_checkpoint (
    user_id               VARCHAR(128) NOT NULL COMMENT '用户ID',
    generation            BIGINT NOT NULL DEFAULT 0 COMMENT '扫描回绕代次',
    after_conversation_id VARCHAR(128) COMMENT '已处理的末条同步点会话ID',
    revision              BIGINT NOT NULL DEFAULT 0 COMMENT '检查点并发修订号',
    PRIMARY KEY (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户会话视图修复扫描检查点';

CREATE TABLE IF NOT EXISTS im_device_conversation_delivery (
    user_id         VARCHAR(128) NOT NULL COMMENT '用户ID',
    device_id       VARCHAR(128) NOT NULL COMMENT '设备ID',
    conversation_id VARCHAR(128) NOT NULL COMMENT '会话ID',
    delivered_seq   BIGINT       NOT NULL DEFAULT 0 COMMENT '设备已确认送达的最高序号',
    PRIMARY KEY (user_id, device_id, conversation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='设备会话送达进度';

CREATE TABLE IF NOT EXISTS im_group_fanout_job (
    job_id             VARCHAR(256) NOT NULL COMMENT '任务ID',
    status             INT          NOT NULL COMMENT '任务状态',
    owner_token        VARCHAR(128) COMMENT '租约持有令牌',
    generation         BIGINT       NOT NULL DEFAULT 0 COMMENT '租约代次',
    lease_until        BIGINT       NOT NULL DEFAULT 0 COMMENT '租约到期时间',
    membership_version BIGINT       NOT NULL DEFAULT 0 COMMENT '扇出成员快照版本',
    joined_version     BIGINT       NOT NULL COMMENT '游标成员入群版本',
    cursor_user_id     VARCHAR(128) NOT NULL DEFAULT '' COMMENT '游标成员ID',
    cursor_epoch_id    VARCHAR(256) NOT NULL DEFAULT '' COMMENT '游标成员资格记录ID',
    completed_at       BIGINT       NOT NULL DEFAULT 0 COMMENT '完成时间',
    expire_at          BIGINT       NOT NULL DEFAULT 0 COMMENT '过期时间',
    PRIMARY KEY (job_id),
    KEY idx_im_fanout_job_status_lease (status, lease_until),
    KEY idx_im_fanout_job_status_expire (status, expire_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='群消息扇出任务与续传位置';

CREATE TABLE IF NOT EXISTS im_conversation_version_cursor (
    owner_user_id VARCHAR(128) NOT NULL COMMENT '所属用户ID',
    version_id    VARCHAR(64)  NOT NULL COMMENT '版本序列ID',
    version       BIGINT       NOT NULL DEFAULT 0 COMMENT '当前版本号',
    updated_at    BIGINT       NOT NULL DEFAULT 0 COMMENT '更新时间',
    PRIMARY KEY (owner_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户会话列表增量同步游标';

CREATE TABLE IF NOT EXISTS im_conversation_version_log (
    log_id          VARCHAR(256) NOT NULL COMMENT '日志ID',
    owner_user_id   VARCHAR(128) NOT NULL COMMENT '所属用户ID',
    version_id      VARCHAR(64)  NOT NULL COMMENT '版本序列ID',
    version         BIGINT       NOT NULL COMMENT '变更版本号',
    conversation_id VARCHAR(128) NOT NULL COMMENT '会话ID',
    operation       VARCHAR(32)  NOT NULL COMMENT '变更操作',
    idempotency_key VARCHAR(256) COMMENT '幂等键',
    created_at      BIGINT       NOT NULL DEFAULT 0 COMMENT '变更时间',
    PRIMARY KEY (log_id),
    UNIQUE KEY uk_im_conv_ver_log_idem (owner_user_id, idempotency_key),
    UNIQUE KEY uk_im_conv_ver_log_owner_vid_ver (owner_user_id, version_id, version),
    KEY idx_im_conv_ver_log_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户会话列表变更日志';

CREATE TABLE IF NOT EXISTS im_control_event_cursor (
    cursor_id  VARCHAR(64) NOT NULL COMMENT '游标ID',
    cursor_val BIGINT      NOT NULL DEFAULT 0 COMMENT '当前游标值',
    PRIMARY KEY (cursor_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='控制事件游标分配';

CREATE TABLE IF NOT EXISTS im_control_event (
    event_id            VARCHAR(256) NOT NULL COMMENT '事件ID',
    cursor_val          BIGINT       NOT NULL COMMENT '事件游标',
    cursor_shard        INT          NOT NULL COMMENT '游标分片',
    conversation_id     VARCHAR(128) NOT NULL COMMENT '会话ID',
    type_code           INT          NOT NULL COMMENT '事件类型码',
    payload             TEXT COMMENT '事件载荷',
    delivery_state_code INT          NOT NULL COMMENT '投递状态码',
    delivery_attempt    INT          NOT NULL DEFAULT 0 COMMENT '投递尝试次数',
    claim_token         VARCHAR(64) COMMENT '领取令牌',
    created_at          BIGINT       NOT NULL DEFAULT 0 COMMENT '创建时间',
    expires_at          BIGINT       NOT NULL DEFAULT 0 COMMENT '事件过期时间',
    claim_expires_at    BIGINT       NOT NULL DEFAULT 0 COMMENT '领取租约到期时间',
    delivered_at        BIGINT       NOT NULL DEFAULT 0 COMMENT '投递完成时间',
    PRIMARY KEY (event_id),
    KEY idx_im_ctrl_evt_pending_shard (cursor_shard, delivery_state_code, cursor_val, expires_at),
    KEY idx_im_ctrl_evt_state_shard_cursor (delivery_state_code, cursor_shard, cursor_val, expires_at),
    KEY idx_im_ctrl_evt_claim_exp_shard (cursor_shard, delivery_state_code, claim_expires_at, cursor_val),
    KEY idx_im_ctrl_evt_expires (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='控制事件与投递状态';

CREATE TABLE IF NOT EXISTS im_control_event_target (
    target_user_id VARCHAR(128) NOT NULL COMMENT '接收人ID',
    cursor_val     BIGINT       NOT NULL COMMENT '事件游标',
    event_id       VARCHAR(256) NOT NULL COMMENT '事件ID',
    PRIMARY KEY (target_user_id, event_id),
    KEY idx_im_ctrl_evt_target_cursor (target_user_id, cursor_val, event_id),
    KEY idx_im_ctrl_evt_target_event (event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='控制事件接收人索引';

CREATE TABLE IF NOT EXISTS im_media_object (
    media_id        VARCHAR(128) NOT NULL COMMENT '媒体ID',
    tenant_id       VARCHAR(64)  NOT NULL DEFAULT 'default' COMMENT '租户ID',
    owner_id        VARCHAR(128) NOT NULL COMMENT '所有者ID',
    media_type      VARCHAR(32)  NOT NULL COMMENT '媒体类型',
    file_name       VARCHAR(512) COMMENT '文件名',
    mime_type       VARCHAR(128) NOT NULL COMMENT 'MIME类型',
    file_size       BIGINT       NOT NULL DEFAULT 0 COMMENT '文件大小（字节）',
    checksum        VARCHAR(128) COMMENT '文件校验值',
    width           INT COMMENT '宽度（像素）',
    height          INT COMMENT '高度（像素）',
    duration_ms     INT COMMENT '时长（毫秒）',
    storage_profile VARCHAR(64)  NOT NULL COMMENT '存储配置标识',
    bucket          VARCHAR(128) NOT NULL COMMENT '存储桶',
    object_key      VARCHAR(512) NOT NULL COMMENT '对象键',
    status          VARCHAR(32)  NOT NULL COMMENT '文件状态',
    created_at      BIGINT       NOT NULL DEFAULT 0 COMMENT '创建时间',
    updated_at      BIGINT       NOT NULL DEFAULT 0 COMMENT '更新时间',
    PRIMARY KEY (media_id),
    KEY idx_im_media_object_tenant_owner_created (tenant_id, owner_id, created_at),
    KEY idx_im_media_object_status_updated (status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='媒体原始文件';

CREATE TABLE IF NOT EXISTS im_media_upload_session (
    upload_id          VARCHAR(128) NOT NULL COMMENT '上传会话ID',
    media_id           VARCHAR(128) NOT NULL COMMENT '媒体ID',
    tenant_id          VARCHAR(64)  NOT NULL DEFAULT 'default' COMMENT '租户ID',
    owner_id           VARCHAR(128) NOT NULL COMMENT '所有者ID',
    provider_upload_id VARCHAR(256) COMMENT '存储服务上传ID',
    upload_mode        VARCHAR(32)  NOT NULL COMMENT '上传方式',
    expected_size      BIGINT       NOT NULL DEFAULT 0 COMMENT '预期大小（字节）',
    expected_checksum  VARCHAR(128) COMMENT '预期校验值',
    part_size          BIGINT       NOT NULL DEFAULT 0 COMMENT '分片大小（字节）',
    status             VARCHAR(32)  NOT NULL COMMENT '上传状态',
    expires_at         BIGINT       NOT NULL DEFAULT 0 COMMENT '过期时间',
    created_at         BIGINT       NOT NULL DEFAULT 0 COMMENT '创建时间',
    updated_at         BIGINT       NOT NULL DEFAULT 0 COMMENT '更新时间',
    PRIMARY KEY (upload_id),
    UNIQUE KEY uq_im_media_upload_session_media (media_id),
    KEY idx_im_media_upload_status_expires (status, expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='媒体上传会话';

CREATE TABLE IF NOT EXISTS im_media_variant (
    variant_id      VARCHAR(128) NOT NULL COMMENT '派生文件ID',
    media_id        VARCHAR(128) NOT NULL COMMENT '原媒体ID',
    tenant_id       VARCHAR(64)  NOT NULL DEFAULT 'default' COMMENT '租户ID',
    variant_type    VARCHAR(32)  NOT NULL COMMENT '派生类型',
    storage_profile VARCHAR(64)  NOT NULL COMMENT '存储配置标识',
    bucket          VARCHAR(128) NOT NULL COMMENT '存储桶',
    object_key      VARCHAR(512) NOT NULL COMMENT '对象键',
    mime_type       VARCHAR(128) NOT NULL COMMENT 'MIME类型',
    file_size       BIGINT       NOT NULL DEFAULT 0 COMMENT '文件大小（字节）',
    width           INT COMMENT '宽度（像素）',
    height          INT COMMENT '高度（像素）',
    status          VARCHAR(32)  NOT NULL COMMENT '文件状态',
    created_at      BIGINT       NOT NULL DEFAULT 0 COMMENT '创建时间',
    updated_at      BIGINT       NOT NULL DEFAULT 0 COMMENT '更新时间',
    PRIMARY KEY (variant_id),
    UNIQUE KEY uq_im_media_variant_media_type (media_id, variant_type),
    KEY idx_im_media_variant_media_status (media_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='媒体派生文件';

CREATE TABLE IF NOT EXISTS im_media_task (
    task_id          VARCHAR(128) NOT NULL COMMENT '任务ID',
    media_id         VARCHAR(128) NOT NULL COMMENT '媒体ID',
    tenant_id        VARCHAR(64)  NOT NULL DEFAULT 'default' COMMENT '租户ID',
    task_type        VARCHAR(64)  NOT NULL COMMENT '任务类型',
    status           VARCHAR(32)  NOT NULL COMMENT '任务状态',
    retry_count      INT          NOT NULL DEFAULT 0 COMMENT '已重试次数',
    max_retries      INT          NOT NULL DEFAULT 5 COMMENT '最大重试次数',
    next_retry_at    BIGINT       NOT NULL DEFAULT 0 COMMENT '下次重试时间',
    lease_owner      VARCHAR(128) COMMENT '租约持有者',
    lease_expires_at BIGINT       NOT NULL DEFAULT 0 COMMENT '租约到期时间',
    last_error       VARCHAR(1024) COMMENT '最近错误',
    created_at       BIGINT       NOT NULL DEFAULT 0 COMMENT '创建时间',
    updated_at       BIGINT       NOT NULL DEFAULT 0 COMMENT '更新时间',
    PRIMARY KEY (task_id),
    UNIQUE KEY uq_im_media_task_media_type (media_id, task_type),
    KEY idx_im_media_task_status_next_retry (status, next_retry_at),
    KEY idx_im_media_task_status_lease (status, lease_expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='媒体处理任务';
