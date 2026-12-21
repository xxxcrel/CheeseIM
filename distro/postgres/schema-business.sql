-- CheeseIM 业务存储 PostgreSQL 建表、索引与热点表 HOT 更新调优脚本。
-- 用法：psql "$POSTGRES_URI" -f distro/postgres/schema-business.sql

CREATE TABLE IF NOT EXISTS im_user (
    user_id           VARCHAR(128) NOT NULL,
    nickname          VARCHAR(256),
    avatar_url        VARCHAR(512),
    ex                TEXT,
    app_manager_level INTEGER      NOT NULL DEFAULT 0,
    receive_opt       INTEGER      NOT NULL DEFAULT 0,
    create_time       BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id)
);

COMMENT ON TABLE im_user IS '用户资料';
COMMENT ON COLUMN im_user.user_id IS '用户ID';
COMMENT ON COLUMN im_user.nickname IS '昵称';
COMMENT ON COLUMN im_user.avatar_url IS '头像地址';
COMMENT ON COLUMN im_user.ex IS '扩展信息';
COMMENT ON COLUMN im_user.app_manager_level IS '应用管理级别';
COMMENT ON COLUMN im_user.receive_opt IS '全局消息接收选项';
COMMENT ON COLUMN im_user.create_time IS '注册时间';

CREATE INDEX IF NOT EXISTS idx_im_user_level_create
    ON im_user (app_manager_level, create_time DESC);

CREATE TABLE IF NOT EXISTS im_user_security_state (
    user_id           VARCHAR(128) NOT NULL,
    token_version     BIGINT       NOT NULL DEFAULT 1,
    banned            BOOLEAN      NOT NULL DEFAULT FALSE,
    revoked_before_ms BIGINT,
    updated_at        BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id)
);

COMMENT ON TABLE im_user_security_state IS '用户登录与封禁状态';
COMMENT ON COLUMN im_user_security_state.user_id IS '用户ID';
COMMENT ON COLUMN im_user_security_state.token_version IS '令牌版本';
COMMENT ON COLUMN im_user_security_state.banned IS '是否封禁';
COMMENT ON COLUMN im_user_security_state.revoked_before_ms IS '此时间前签发的令牌失效（毫秒）';
COMMENT ON COLUMN im_user_security_state.updated_at IS '更新时间';

CREATE TABLE IF NOT EXISTS im_blacklist (
    owner_user_id    VARCHAR(128) NOT NULL,
    block_user_id    VARCHAR(128) NOT NULL,
    add_source       INTEGER      NOT NULL DEFAULT 0,
    operator_user_id VARCHAR(128),
    ex               TEXT,
    created_at       BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (owner_user_id, block_user_id)
);

COMMENT ON TABLE im_blacklist IS '用户黑名单';
COMMENT ON COLUMN im_blacklist.owner_user_id IS '所属用户ID';
COMMENT ON COLUMN im_blacklist.block_user_id IS '被拉黑用户ID';
COMMENT ON COLUMN im_blacklist.add_source IS '添加来源';
COMMENT ON COLUMN im_blacklist.operator_user_id IS '操作人ID';
COMMENT ON COLUMN im_blacklist.ex IS '扩展信息';
COMMENT ON COLUMN im_blacklist.created_at IS '拉黑时间';

CREATE TABLE IF NOT EXISTS im_friendship (
    owner_user_id    VARCHAR(128) NOT NULL,
    friend_user_id   VARCHAR(128) NOT NULL,
    remark           VARCHAR(256),
    add_source       INTEGER      NOT NULL DEFAULT 0,
    operator_user_id VARCHAR(128),
    is_pinned        BOOLEAN      NOT NULL DEFAULT FALSE,
    ex               TEXT,
    created_at       BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (owner_user_id, friend_user_id)
);

COMMENT ON TABLE im_friendship IS '单向好友关系';
COMMENT ON COLUMN im_friendship.owner_user_id IS '所属用户ID';
COMMENT ON COLUMN im_friendship.friend_user_id IS '好友ID';
COMMENT ON COLUMN im_friendship.remark IS '好友备注';
COMMENT ON COLUMN im_friendship.add_source IS '添加来源';
COMMENT ON COLUMN im_friendship.operator_user_id IS '操作人ID';
COMMENT ON COLUMN im_friendship.is_pinned IS '是否置顶';
COMMENT ON COLUMN im_friendship.ex IS '扩展信息';
COMMENT ON COLUMN im_friendship.created_at IS '添加时间';

CREATE INDEX IF NOT EXISTS idx_im_friendship_owner_pinned_created
    ON im_friendship (owner_user_id, is_pinned DESC, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_im_friendship_friend
    ON im_friendship (friend_user_id);

CREATE TABLE IF NOT EXISTS im_friend_request (
    from_user_id    VARCHAR(128) NOT NULL,
    to_user_id      VARCHAR(128) NOT NULL,
    handle_result   INTEGER      NOT NULL DEFAULT 0,
    req_msg         VARCHAR(512),
    handler_user_id VARCHAR(128),
    handle_msg      VARCHAR(512),
    handle_time     BIGINT       NOT NULL DEFAULT 0,
    ex              TEXT,
    create_time     BIGINT       NOT NULL DEFAULT 0,
    updated_at      BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (from_user_id, to_user_id)
);

COMMENT ON TABLE im_friend_request IS '好友申请';
COMMENT ON COLUMN im_friend_request.from_user_id IS '申请人ID';
COMMENT ON COLUMN im_friend_request.to_user_id IS '接收人ID';
COMMENT ON COLUMN im_friend_request.handle_result IS '处理结果';
COMMENT ON COLUMN im_friend_request.req_msg IS '申请留言';
COMMENT ON COLUMN im_friend_request.handler_user_id IS '处理人ID';
COMMENT ON COLUMN im_friend_request.handle_msg IS '处理说明';
COMMENT ON COLUMN im_friend_request.handle_time IS '处理时间';
COMMENT ON COLUMN im_friend_request.ex IS '扩展信息';
COMMENT ON COLUMN im_friend_request.create_time IS '申请时间';
COMMENT ON COLUMN im_friend_request.updated_at IS '更新时间';

CREATE INDEX IF NOT EXISTS idx_im_friend_request_incoming
    ON im_friend_request (to_user_id, handle_result, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_im_friend_request_outgoing
    ON im_friend_request (from_user_id, handle_result, updated_at DESC);

CREATE TABLE IF NOT EXISTS im_group (
    group_id                 VARCHAR(128) NOT NULL,
    group_name               VARCHAR(256),
    notification             TEXT,
    introduction             TEXT,
    avatar_url               VARCHAR(512),
    ex                       TEXT,
    status                   INTEGER      NOT NULL DEFAULT 0,
    creator_user_id          VARCHAR(128),
    group_type               INTEGER      NOT NULL DEFAULT 0,
    need_verification        INTEGER      NOT NULL DEFAULT 0,
    look_member_info         INTEGER      NOT NULL DEFAULT 0,
    apply_member_friend      INTEGER      NOT NULL DEFAULT 0,
    notification_update_time BIGINT       NOT NULL DEFAULT 0,
    notification_user_id     VARCHAR(128),
    membership_version       BIGINT       NOT NULL DEFAULT 0,
    create_time              BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (group_id)
);

COMMENT ON TABLE im_group IS '群资料与成员管理策略';
COMMENT ON COLUMN im_group.group_id IS '群ID';
COMMENT ON COLUMN im_group.group_name IS '群名称';
COMMENT ON COLUMN im_group.notification IS '群公告';
COMMENT ON COLUMN im_group.introduction IS '群简介';
COMMENT ON COLUMN im_group.avatar_url IS '群头像地址';
COMMENT ON COLUMN im_group.ex IS '扩展信息';
COMMENT ON COLUMN im_group.status IS '群状态';
COMMENT ON COLUMN im_group.creator_user_id IS '创建人ID';
COMMENT ON COLUMN im_group.group_type IS '群类型';
COMMENT ON COLUMN im_group.need_verification IS '入群验证方式';
COMMENT ON COLUMN im_group.look_member_info IS '成员资料查看权限';
COMMENT ON COLUMN im_group.apply_member_friend IS '群内加好友权限';
COMMENT ON COLUMN im_group.notification_update_time IS '公告更新时间';
COMMENT ON COLUMN im_group.notification_user_id IS '公告发布人ID';
COMMENT ON COLUMN im_group.membership_version IS '群成员关系版本';
COMMENT ON COLUMN im_group.create_time IS '建群时间';

CREATE INDEX IF NOT EXISTS idx_im_group_status_create
    ON im_group (status, create_time DESC);

CREATE TABLE IF NOT EXISTS im_group_request (
    user_id         VARCHAR(128) NOT NULL,
    group_id        VARCHAR(128) NOT NULL,
    handle_result   INTEGER      NOT NULL DEFAULT 0,
    req_msg         VARCHAR(512),
    handled_msg     VARCHAR(512),
    handle_user_id  VARCHAR(128),
    handled_time    BIGINT       NOT NULL DEFAULT 0,
    join_source     INTEGER      NOT NULL DEFAULT 0,
    inviter_user_id VARCHAR(128),
    ex              TEXT,
    req_time        BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, group_id)
);

COMMENT ON TABLE im_group_request IS '入群申请';
COMMENT ON COLUMN im_group_request.user_id IS '申请人ID';
COMMENT ON COLUMN im_group_request.group_id IS '群ID';
COMMENT ON COLUMN im_group_request.handle_result IS '处理结果';
COMMENT ON COLUMN im_group_request.req_msg IS '申请留言';
COMMENT ON COLUMN im_group_request.handled_msg IS '处理说明';
COMMENT ON COLUMN im_group_request.handle_user_id IS '处理人ID';
COMMENT ON COLUMN im_group_request.handled_time IS '处理时间';
COMMENT ON COLUMN im_group_request.join_source IS '入群来源';
COMMENT ON COLUMN im_group_request.inviter_user_id IS '邀请人ID';
COMMENT ON COLUMN im_group_request.ex IS '扩展信息';
COMMENT ON COLUMN im_group_request.req_time IS '申请时间';

CREATE INDEX IF NOT EXISTS idx_im_group_request_group_pending
    ON im_group_request (group_id, handle_result, req_time DESC);

CREATE INDEX IF NOT EXISTS idx_im_group_request_user_req
    ON im_group_request (user_id, req_time DESC);

CREATE TABLE IF NOT EXISTS im_conversation_sequence (
    conversation_id VARCHAR(128) NOT NULL,
    max_seq         BIGINT       NOT NULL DEFAULT 0,
    min_seq         BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (conversation_id)
);

COMMENT ON TABLE im_conversation_sequence IS '会话序号分配';
COMMENT ON COLUMN im_conversation_sequence.conversation_id IS '会话ID';
COMMENT ON COLUMN im_conversation_sequence.max_seq IS '已预留号段上界';
COMMENT ON COLUMN im_conversation_sequence.min_seq IS '会话序号下界';

CREATE TABLE IF NOT EXISTS im_dlt_redrive_audit (
    operation_id VARCHAR(128) NOT NULL,
    source_topic VARCHAR(128) NOT NULL,
    dlt_topic    VARCHAR(160) NOT NULL,
    partition_id INTEGER      NOT NULL,
    dlt_offset   BIGINT       NOT NULL,
    checksum     VARCHAR(128) NOT NULL,
    operator_id  VARCHAR(128) NOT NULL,
    reason       VARCHAR(512),
    status       INTEGER      NOT NULL,
    owner_token  VARCHAR(128),
    generation   BIGINT       NOT NULL DEFAULT 0,
    lease_until  BIGINT       NOT NULL DEFAULT 0,
    created_at   BIGINT       NOT NULL DEFAULT 0,
    completed_at BIGINT       NOT NULL DEFAULT 0,
    failed_at    BIGINT       NOT NULL DEFAULT 0,
    error        VARCHAR(512),
    PRIMARY KEY (operation_id)
);

COMMENT ON TABLE im_dlt_redrive_audit IS '死信重放审计';
COMMENT ON COLUMN im_dlt_redrive_audit.operation_id IS '操作ID';
COMMENT ON COLUMN im_dlt_redrive_audit.source_topic IS '原始主题';
COMMENT ON COLUMN im_dlt_redrive_audit.dlt_topic IS '死信主题';
COMMENT ON COLUMN im_dlt_redrive_audit.partition_id IS '死信分区';
COMMENT ON COLUMN im_dlt_redrive_audit.dlt_offset IS '死信偏移量';
COMMENT ON COLUMN im_dlt_redrive_audit.checksum IS '消息校验值';
COMMENT ON COLUMN im_dlt_redrive_audit.operator_id IS '操作人ID';
COMMENT ON COLUMN im_dlt_redrive_audit.reason IS '重放原因';
COMMENT ON COLUMN im_dlt_redrive_audit.status IS '重放状态';
COMMENT ON COLUMN im_dlt_redrive_audit.owner_token IS '租约持有令牌';
COMMENT ON COLUMN im_dlt_redrive_audit.generation IS '租约代次';
COMMENT ON COLUMN im_dlt_redrive_audit.lease_until IS '租约到期时间';
COMMENT ON COLUMN im_dlt_redrive_audit.created_at IS '创建时间';
COMMENT ON COLUMN im_dlt_redrive_audit.completed_at IS '完成时间';
COMMENT ON COLUMN im_dlt_redrive_audit.failed_at IS '失败时间';
COMMENT ON COLUMN im_dlt_redrive_audit.error IS '失败原因';

CREATE INDEX IF NOT EXISTS idx_im_dlt_audit_record_created
    ON im_dlt_redrive_audit (dlt_topic, partition_id, dlt_offset, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_im_dlt_audit_status_lease
    ON im_dlt_redrive_audit (status, lease_until);

-- ==================== 群成员、会话、同步水位、扇出任务与控制事件 ====================

CREATE TABLE IF NOT EXISTS im_group_member (
    group_id         VARCHAR(128) NOT NULL,
    user_id          VARCHAR(128) NOT NULL,
    nickname         VARCHAR(256),
    avatar_url       VARCHAR(512),
    role_level       INTEGER      NOT NULL DEFAULT 1,
    join_source      INTEGER      NOT NULL DEFAULT 0,
    inviter_user_id  VARCHAR(128),
    operator_user_id VARCHAR(128),
    mute_end_time    BIGINT       NOT NULL DEFAULT 0,
    ex               TEXT,
    join_time        BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (group_id, user_id)
);

COMMENT ON TABLE im_group_member IS '当前群成员';
COMMENT ON COLUMN im_group_member.group_id IS '群ID';
COMMENT ON COLUMN im_group_member.user_id IS '成员ID';
COMMENT ON COLUMN im_group_member.nickname IS '群昵称';
COMMENT ON COLUMN im_group_member.avatar_url IS '成员头像地址';
COMMENT ON COLUMN im_group_member.role_level IS '群角色级别';
COMMENT ON COLUMN im_group_member.join_source IS '入群来源';
COMMENT ON COLUMN im_group_member.inviter_user_id IS '邀请人ID';
COMMENT ON COLUMN im_group_member.operator_user_id IS '操作人ID';
COMMENT ON COLUMN im_group_member.mute_end_time IS '禁言截止时间';
COMMENT ON COLUMN im_group_member.ex IS '扩展信息';
COMMENT ON COLUMN im_group_member.join_time IS '入群时间';

CREATE INDEX IF NOT EXISTS idx_im_group_member_group_role_join
    ON im_group_member (group_id, role_level DESC, join_time ASC);

CREATE INDEX IF NOT EXISTS idx_im_group_member_user_role_join
    ON im_group_member (user_id, role_level DESC, join_time ASC);

CREATE INDEX IF NOT EXISTS idx_im_group_member_user_group
    ON im_group_member (user_id, group_id);

CREATE TABLE IF NOT EXISTS im_group_member_epoch (
    epoch_id               VARCHAR(256) NOT NULL,
    group_id               VARCHAR(128) NOT NULL,
    user_id                VARCHAR(128) NOT NULL,
    joined_version         BIGINT       NOT NULL,
    left_version_exclusive BIGINT       NOT NULL,
    PRIMARY KEY (epoch_id),
    CONSTRAINT uk_im_group_epoch_joined UNIQUE (group_id, user_id, joined_version)
);

COMMENT ON TABLE im_group_member_epoch IS '群成员资格的有效版本区间';
COMMENT ON COLUMN im_group_member_epoch.epoch_id IS '成员资格记录ID';
COMMENT ON COLUMN im_group_member_epoch.group_id IS '群ID';
COMMENT ON COLUMN im_group_member_epoch.user_id IS '成员ID';
COMMENT ON COLUMN im_group_member_epoch.joined_version IS '入群版本（含）';
COMMENT ON COLUMN im_group_member_epoch.left_version_exclusive IS '离群版本（不含）';

CREATE INDEX IF NOT EXISTS idx_im_group_epoch_snapshot
    ON im_group_member_epoch (group_id, joined_version ASC, user_id ASC, epoch_id ASC, left_version_exclusive);

CREATE UNIQUE INDEX IF NOT EXISTS uk_im_group_epoch_active
    ON im_group_member_epoch (group_id, user_id, left_version_exclusive);

CREATE TABLE IF NOT EXISTS im_user_conversation (
    owner_user_id       VARCHAR(128) NOT NULL,
    conversation_id     VARCHAR(128) NOT NULL,
    conversation_type   INTEGER      NOT NULL DEFAULT 0,
    target_id           VARCHAR(128),
    receive_opt         INTEGER      NOT NULL DEFAULT 0,
    unread_count        INTEGER      NOT NULL DEFAULT 0,
    pinned              BOOLEAN      NOT NULL DEFAULT FALSE,
    attached_info       TEXT,
    group_at_type       INTEGER      NOT NULL DEFAULT 0,
    auto_cleanup        BOOLEAN      NOT NULL DEFAULT FALSE,
    auto_cleanup_cycle  BIGINT       NOT NULL DEFAULT 0,
    latest_cleanup_time BIGINT       NOT NULL DEFAULT 0,
    created_at          BIGINT       NOT NULL DEFAULT 0,
    updated_at          BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (owner_user_id, conversation_id)
);

COMMENT ON TABLE im_user_conversation IS '用户会话视图与个性化设置';
COMMENT ON COLUMN im_user_conversation.owner_user_id IS '所属用户ID';
COMMENT ON COLUMN im_user_conversation.conversation_id IS '会话ID';
COMMENT ON COLUMN im_user_conversation.conversation_type IS '会话类型';
COMMENT ON COLUMN im_user_conversation.target_id IS '会话对象ID';
COMMENT ON COLUMN im_user_conversation.receive_opt IS '消息接收选项';
COMMENT ON COLUMN im_user_conversation.unread_count IS '未读数';
COMMENT ON COLUMN im_user_conversation.pinned IS '是否置顶';
COMMENT ON COLUMN im_user_conversation.attached_info IS '附加信息';
COMMENT ON COLUMN im_user_conversation.group_at_type IS '群内提及类型';
COMMENT ON COLUMN im_user_conversation.auto_cleanup IS '是否自动清理';
COMMENT ON COLUMN im_user_conversation.auto_cleanup_cycle IS '自动清理周期';
COMMENT ON COLUMN im_user_conversation.latest_cleanup_time IS '最近清理时间';
COMMENT ON COLUMN im_user_conversation.created_at IS '创建时间';
COMMENT ON COLUMN im_user_conversation.updated_at IS '更新时间';

CREATE INDEX IF NOT EXISTS idx_im_user_conv_owner_updated
    ON im_user_conversation (owner_user_id, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_im_user_conv_owner_pinned_updated
    ON im_user_conversation (owner_user_id, pinned DESC, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_im_user_conv_conv_owner
    ON im_user_conversation (conversation_id, owner_user_id);

CREATE INDEX IF NOT EXISTS idx_im_user_conv_owner_opt_updated
    ON im_user_conversation (owner_user_id, receive_opt, updated_at DESC);

CREATE TABLE IF NOT EXISTS im_conversation_delivery_preference (
    conversation_id VARCHAR(128) NOT NULL,
    owner_user_id   VARCHAR(128) NOT NULL,
    receive_option  INTEGER      NOT NULL,
    updated_at      BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (conversation_id, owner_user_id)
);

COMMENT ON TABLE im_conversation_delivery_preference IS '用户会话投递偏好';
COMMENT ON COLUMN im_conversation_delivery_preference.conversation_id IS '会话ID';
COMMENT ON COLUMN im_conversation_delivery_preference.owner_user_id IS '所属用户ID';
COMMENT ON COLUMN im_conversation_delivery_preference.receive_option IS '消息接收选项';
COMMENT ON COLUMN im_conversation_delivery_preference.updated_at IS '更新时间';

CREATE INDEX IF NOT EXISTS idx_im_conv_pref_conv_opt
    ON im_conversation_delivery_preference (conversation_id, receive_option, owner_user_id);

CREATE TABLE IF NOT EXISTS im_user_conversation_sync_point (
    user_id         VARCHAR(128) NOT NULL,
    conversation_id VARCHAR(128) NOT NULL,
    read_seq        BIGINT       NOT NULL DEFAULT 0,
    max_seq         BIGINT       NOT NULL DEFAULT 0,
    min_seq         BIGINT       NOT NULL DEFAULT 0,
    deleted_seq     BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, conversation_id)
);

COMMENT ON TABLE im_user_conversation_sync_point IS '用户会话同步进度';
COMMENT ON COLUMN im_user_conversation_sync_point.user_id IS '用户ID';
COMMENT ON COLUMN im_user_conversation_sync_point.conversation_id IS '会话ID';
COMMENT ON COLUMN im_user_conversation_sync_point.read_seq IS '已读至此序号';
COMMENT ON COLUMN im_user_conversation_sync_point.max_seq IS '用户已知最高消息序号';
COMMENT ON COLUMN im_user_conversation_sync_point.min_seq IS '历史清空至此序号（含）';
COMMENT ON COLUMN im_user_conversation_sync_point.deleted_seq IS '删除会话时的个人消息序号';

CREATE TABLE IF NOT EXISTS im_conversation_view_repair_checkpoint (
    user_id               VARCHAR(128) NOT NULL,
    generation            BIGINT NOT NULL DEFAULT 0,
    after_conversation_id VARCHAR(128),
    revision              BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id)
);
COMMENT ON TABLE im_conversation_view_repair_checkpoint IS '用户会话视图修复扫描检查点';
COMMENT ON COLUMN im_conversation_view_repair_checkpoint.user_id IS '用户ID';
COMMENT ON COLUMN im_conversation_view_repair_checkpoint.generation IS '扫描回绕代次';
COMMENT ON COLUMN im_conversation_view_repair_checkpoint.after_conversation_id IS '已处理的末条同步点会话ID';
COMMENT ON COLUMN im_conversation_view_repair_checkpoint.revision IS '检查点并发修订号';

CREATE TABLE IF NOT EXISTS im_device_conversation_delivery (
    user_id         VARCHAR(128) NOT NULL,
    device_id       VARCHAR(128) NOT NULL,
    conversation_id VARCHAR(128) NOT NULL,
    delivered_seq   BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, device_id, conversation_id)
);

COMMENT ON TABLE im_device_conversation_delivery IS '设备会话送达进度';
COMMENT ON COLUMN im_device_conversation_delivery.user_id IS '用户ID';
COMMENT ON COLUMN im_device_conversation_delivery.device_id IS '设备ID';
COMMENT ON COLUMN im_device_conversation_delivery.conversation_id IS '会话ID';
COMMENT ON COLUMN im_device_conversation_delivery.delivered_seq IS '设备已确认送达的最高序号';

CREATE TABLE IF NOT EXISTS im_group_fanout_job (
    job_id             VARCHAR(256) NOT NULL,
    status             INTEGER      NOT NULL,
    owner_token        VARCHAR(128),
    generation         BIGINT       NOT NULL DEFAULT 0,
    lease_until        BIGINT       NOT NULL DEFAULT 0,
    membership_version BIGINT       NOT NULL DEFAULT 0,
    joined_version     BIGINT       NOT NULL,
    cursor_user_id     VARCHAR(128) NOT NULL DEFAULT '',
    cursor_epoch_id    VARCHAR(256) NOT NULL DEFAULT '',
    completed_at       BIGINT       NOT NULL DEFAULT 0,
    expire_at          BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (job_id)
);

COMMENT ON TABLE im_group_fanout_job IS '群消息扇出任务与续传位置';
COMMENT ON COLUMN im_group_fanout_job.job_id IS '任务ID';
COMMENT ON COLUMN im_group_fanout_job.status IS '任务状态';
COMMENT ON COLUMN im_group_fanout_job.owner_token IS '租约持有令牌';
COMMENT ON COLUMN im_group_fanout_job.generation IS '租约代次';
COMMENT ON COLUMN im_group_fanout_job.lease_until IS '租约到期时间';
COMMENT ON COLUMN im_group_fanout_job.membership_version IS '扇出成员快照版本';
COMMENT ON COLUMN im_group_fanout_job.joined_version IS '游标成员入群版本';
COMMENT ON COLUMN im_group_fanout_job.cursor_user_id IS '游标成员ID';
COMMENT ON COLUMN im_group_fanout_job.cursor_epoch_id IS '游标成员资格记录ID';
COMMENT ON COLUMN im_group_fanout_job.completed_at IS '完成时间';
COMMENT ON COLUMN im_group_fanout_job.expire_at IS '过期时间';

CREATE INDEX IF NOT EXISTS idx_im_fanout_job_status_lease
    ON im_group_fanout_job (status, lease_until);

CREATE INDEX IF NOT EXISTS idx_im_fanout_job_status_expire
    ON im_group_fanout_job (status, expire_at);

CREATE TABLE IF NOT EXISTS im_conversation_version_cursor (
    owner_user_id VARCHAR(128) NOT NULL,
    version_id    VARCHAR(64)  NOT NULL,
    version       BIGINT       NOT NULL DEFAULT 0,
    updated_at    BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (owner_user_id)
);

COMMENT ON TABLE im_conversation_version_cursor IS '用户会话列表增量同步游标';
COMMENT ON COLUMN im_conversation_version_cursor.owner_user_id IS '所属用户ID';
COMMENT ON COLUMN im_conversation_version_cursor.version_id IS '版本序列ID';
COMMENT ON COLUMN im_conversation_version_cursor.version IS '当前版本号';
COMMENT ON COLUMN im_conversation_version_cursor.updated_at IS '更新时间';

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
    CONSTRAINT uk_im_conv_ver_log_idem UNIQUE (owner_user_id, idempotency_key)
);

COMMENT ON TABLE im_conversation_version_log IS '用户会话列表变更日志';
COMMENT ON COLUMN im_conversation_version_log.log_id IS '日志ID';
COMMENT ON COLUMN im_conversation_version_log.owner_user_id IS '所属用户ID';
COMMENT ON COLUMN im_conversation_version_log.version_id IS '版本序列ID';
COMMENT ON COLUMN im_conversation_version_log.version IS '变更版本号';
COMMENT ON COLUMN im_conversation_version_log.conversation_id IS '会话ID';
COMMENT ON COLUMN im_conversation_version_log.operation IS '变更操作';
COMMENT ON COLUMN im_conversation_version_log.idempotency_key IS '幂等键';
COMMENT ON COLUMN im_conversation_version_log.created_at IS '变更时间';

CREATE UNIQUE INDEX IF NOT EXISTS uk_im_conv_ver_log_owner_vid_ver
    ON im_conversation_version_log (owner_user_id, version_id, version ASC);

CREATE INDEX IF NOT EXISTS idx_im_conv_ver_log_created
    ON im_conversation_version_log (created_at);

CREATE TABLE IF NOT EXISTS im_control_event_cursor (
    cursor_id  VARCHAR(64) NOT NULL,
    cursor_val BIGINT      NOT NULL DEFAULT 0,
    PRIMARY KEY (cursor_id)
);

COMMENT ON TABLE im_control_event_cursor IS '控制事件游标分配';
COMMENT ON COLUMN im_control_event_cursor.cursor_id IS '游标ID';
COMMENT ON COLUMN im_control_event_cursor.cursor_val IS '当前游标值';

CREATE TABLE IF NOT EXISTS im_control_event (
    event_id            VARCHAR(256) NOT NULL,
    cursor_val          BIGINT       NOT NULL,
    cursor_shard        INTEGER      NOT NULL,
    conversation_id     VARCHAR(128) NOT NULL,
    type_code           INTEGER      NOT NULL,
    payload             TEXT,
    delivery_state_code INTEGER      NOT NULL,
    delivery_attempt    INTEGER      NOT NULL DEFAULT 0,
    claim_token         VARCHAR(64),
    created_at          BIGINT       NOT NULL DEFAULT 0,
    expires_at          BIGINT       NOT NULL DEFAULT 0,
    claim_expires_at    BIGINT       NOT NULL DEFAULT 0,
    delivered_at        BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (event_id)
);

COMMENT ON TABLE im_control_event IS '控制事件与投递状态';
COMMENT ON COLUMN im_control_event.event_id IS '事件ID';
COMMENT ON COLUMN im_control_event.cursor_val IS '事件游标';
COMMENT ON COLUMN im_control_event.cursor_shard IS '游标分片';
COMMENT ON COLUMN im_control_event.conversation_id IS '会话ID';
COMMENT ON COLUMN im_control_event.type_code IS '事件类型码';
COMMENT ON COLUMN im_control_event.payload IS '事件载荷';
COMMENT ON COLUMN im_control_event.delivery_state_code IS '投递状态码';
COMMENT ON COLUMN im_control_event.delivery_attempt IS '投递尝试次数';
COMMENT ON COLUMN im_control_event.claim_token IS '领取令牌';
COMMENT ON COLUMN im_control_event.created_at IS '创建时间';
COMMENT ON COLUMN im_control_event.expires_at IS '事件过期时间';
COMMENT ON COLUMN im_control_event.claim_expires_at IS '领取租约到期时间';
COMMENT ON COLUMN im_control_event.delivered_at IS '投递完成时间';

CREATE INDEX IF NOT EXISTS idx_im_ctrl_evt_pending_shard
    ON im_control_event (cursor_shard, delivery_state_code, cursor_val ASC, expires_at);

CREATE INDEX IF NOT EXISTS idx_im_ctrl_evt_state_shard_cursor
    ON im_control_event (delivery_state_code, cursor_shard, cursor_val ASC, expires_at);

CREATE INDEX IF NOT EXISTS idx_im_ctrl_evt_claim_exp_shard
    ON im_control_event (cursor_shard, delivery_state_code, claim_expires_at, cursor_val ASC);

CREATE INDEX IF NOT EXISTS idx_im_ctrl_evt_expires
    ON im_control_event (expires_at);

CREATE TABLE IF NOT EXISTS im_control_event_target (
    target_user_id VARCHAR(128) NOT NULL,
    cursor_val     BIGINT       NOT NULL,
    event_id       VARCHAR(256) NOT NULL,
    PRIMARY KEY (target_user_id, event_id)
);

COMMENT ON TABLE im_control_event_target IS '控制事件接收人索引';
COMMENT ON COLUMN im_control_event_target.target_user_id IS '接收人ID';
COMMENT ON COLUMN im_control_event_target.cursor_val IS '事件游标';
COMMENT ON COLUMN im_control_event_target.event_id IS '事件ID';

CREATE INDEX IF NOT EXISTS idx_im_ctrl_evt_target_cursor
    ON im_control_event_target (target_user_id, cursor_val ASC, event_id);

CREATE INDEX IF NOT EXISTS idx_im_ctrl_evt_target_event
    ON im_control_event_target (event_id);

CREATE TABLE IF NOT EXISTS im_media_object (
    media_id        VARCHAR(128) NOT NULL,
    tenant_id       VARCHAR(64)  NOT NULL DEFAULT 'default',
    owner_id        VARCHAR(128) NOT NULL,
    media_type      VARCHAR(32)  NOT NULL,
    file_name       VARCHAR(512),
    mime_type       VARCHAR(128) NOT NULL,
    file_size       BIGINT       NOT NULL DEFAULT 0,
    checksum        VARCHAR(128),
    width           INTEGER,
    height          INTEGER,
    duration_ms     INTEGER,
    storage_profile VARCHAR(64)  NOT NULL,
    bucket          VARCHAR(128) NOT NULL,
    object_key      VARCHAR(512) NOT NULL,
    status          VARCHAR(32)  NOT NULL,
    created_at      BIGINT       NOT NULL DEFAULT 0,
    updated_at      BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (media_id)
);

COMMENT ON TABLE im_media_object IS '媒体原始文件';
COMMENT ON COLUMN im_media_object.media_id IS '媒体ID';
COMMENT ON COLUMN im_media_object.tenant_id IS '租户ID';
COMMENT ON COLUMN im_media_object.owner_id IS '所有者ID';
COMMENT ON COLUMN im_media_object.media_type IS '媒体类型';
COMMENT ON COLUMN im_media_object.file_name IS '文件名';
COMMENT ON COLUMN im_media_object.mime_type IS 'MIME类型';
COMMENT ON COLUMN im_media_object.file_size IS '文件大小（字节）';
COMMENT ON COLUMN im_media_object.checksum IS '文件校验值';
COMMENT ON COLUMN im_media_object.width IS '宽度（像素）';
COMMENT ON COLUMN im_media_object.height IS '高度（像素）';
COMMENT ON COLUMN im_media_object.duration_ms IS '时长（毫秒）';
COMMENT ON COLUMN im_media_object.storage_profile IS '存储配置标识';
COMMENT ON COLUMN im_media_object.bucket IS '存储桶';
COMMENT ON COLUMN im_media_object.object_key IS '对象键';
COMMENT ON COLUMN im_media_object.status IS '文件状态';
COMMENT ON COLUMN im_media_object.created_at IS '创建时间';
COMMENT ON COLUMN im_media_object.updated_at IS '更新时间';

CREATE INDEX IF NOT EXISTS idx_im_media_object_tenant_owner_created
    ON im_media_object (tenant_id, owner_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_im_media_object_status_updated
    ON im_media_object (status, updated_at);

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
    CONSTRAINT uq_im_media_upload_session_media UNIQUE (media_id)
);

COMMENT ON TABLE im_media_upload_session IS '媒体上传会话';
COMMENT ON COLUMN im_media_upload_session.upload_id IS '上传会话ID';
COMMENT ON COLUMN im_media_upload_session.media_id IS '媒体ID';
COMMENT ON COLUMN im_media_upload_session.tenant_id IS '租户ID';
COMMENT ON COLUMN im_media_upload_session.owner_id IS '所有者ID';
COMMENT ON COLUMN im_media_upload_session.provider_upload_id IS '存储服务上传ID';
COMMENT ON COLUMN im_media_upload_session.upload_mode IS '上传方式';
COMMENT ON COLUMN im_media_upload_session.expected_size IS '预期大小（字节）';
COMMENT ON COLUMN im_media_upload_session.expected_checksum IS '预期校验值';
COMMENT ON COLUMN im_media_upload_session.part_size IS '分片大小（字节）';
COMMENT ON COLUMN im_media_upload_session.status IS '上传状态';
COMMENT ON COLUMN im_media_upload_session.expires_at IS '过期时间';
COMMENT ON COLUMN im_media_upload_session.created_at IS '创建时间';
COMMENT ON COLUMN im_media_upload_session.updated_at IS '更新时间';

CREATE INDEX IF NOT EXISTS idx_im_media_upload_status_expires
    ON im_media_upload_session (status, expires_at);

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
    width           INTEGER,
    height          INTEGER,
    status          VARCHAR(32)  NOT NULL,
    created_at      BIGINT       NOT NULL DEFAULT 0,
    updated_at      BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (variant_id),
    CONSTRAINT uq_im_media_variant_media_type UNIQUE (media_id, variant_type)
);

COMMENT ON TABLE im_media_variant IS '媒体派生文件';
COMMENT ON COLUMN im_media_variant.variant_id IS '派生文件ID';
COMMENT ON COLUMN im_media_variant.media_id IS '原媒体ID';
COMMENT ON COLUMN im_media_variant.tenant_id IS '租户ID';
COMMENT ON COLUMN im_media_variant.variant_type IS '派生类型';
COMMENT ON COLUMN im_media_variant.storage_profile IS '存储配置标识';
COMMENT ON COLUMN im_media_variant.bucket IS '存储桶';
COMMENT ON COLUMN im_media_variant.object_key IS '对象键';
COMMENT ON COLUMN im_media_variant.mime_type IS 'MIME类型';
COMMENT ON COLUMN im_media_variant.file_size IS '文件大小（字节）';
COMMENT ON COLUMN im_media_variant.width IS '宽度（像素）';
COMMENT ON COLUMN im_media_variant.height IS '高度（像素）';
COMMENT ON COLUMN im_media_variant.status IS '文件状态';
COMMENT ON COLUMN im_media_variant.created_at IS '创建时间';
COMMENT ON COLUMN im_media_variant.updated_at IS '更新时间';

CREATE INDEX IF NOT EXISTS idx_im_media_variant_media_status
    ON im_media_variant (media_id, status);

CREATE TABLE IF NOT EXISTS im_media_task (
    task_id          VARCHAR(128) NOT NULL,
    media_id         VARCHAR(128) NOT NULL,
    tenant_id        VARCHAR(64)  NOT NULL DEFAULT 'default',
    task_type        VARCHAR(64)  NOT NULL,
    status           VARCHAR(32)  NOT NULL,
    retry_count      INTEGER      NOT NULL DEFAULT 0,
    max_retries      INTEGER      NOT NULL DEFAULT 5,
    next_retry_at    BIGINT       NOT NULL DEFAULT 0,
    lease_owner      VARCHAR(128),
    lease_expires_at BIGINT       NOT NULL DEFAULT 0,
    last_error       VARCHAR(1024),
    created_at       BIGINT       NOT NULL DEFAULT 0,
    updated_at       BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (task_id),
    CONSTRAINT uq_im_media_task_media_type UNIQUE (media_id, task_type)
);

COMMENT ON TABLE im_media_task IS '媒体处理任务';
COMMENT ON COLUMN im_media_task.task_id IS '任务ID';
COMMENT ON COLUMN im_media_task.media_id IS '媒体ID';
COMMENT ON COLUMN im_media_task.tenant_id IS '租户ID';
COMMENT ON COLUMN im_media_task.task_type IS '任务类型';
COMMENT ON COLUMN im_media_task.status IS '任务状态';
COMMENT ON COLUMN im_media_task.retry_count IS '已重试次数';
COMMENT ON COLUMN im_media_task.max_retries IS '最大重试次数';
COMMENT ON COLUMN im_media_task.next_retry_at IS '下次重试时间';
COMMENT ON COLUMN im_media_task.lease_owner IS '租约持有者';
COMMENT ON COLUMN im_media_task.lease_expires_at IS '租约到期时间';
COMMENT ON COLUMN im_media_task.last_error IS '最近错误';
COMMENT ON COLUMN im_media_task.created_at IS '创建时间';
COMMENT ON COLUMN im_media_task.updated_at IS '更新时间';

CREATE INDEX IF NOT EXISTS idx_im_media_task_status_next_retry
    ON im_media_task (status, next_retry_at);

CREATE INDEX IF NOT EXISTS idx_im_media_task_status_lease
    ON im_media_task (status, lease_expires_at);

-- 热点更新表开启 HOT 原地更新与激进 autovacuum，避免 MVCC 膨胀。
ALTER TABLE im_conversation_sequence
    SET (fillfactor = 70, autovacuum_vacuum_scale_factor = 0.02);

ALTER TABLE im_user_security_state
    SET (fillfactor = 70, autovacuum_vacuum_scale_factor = 0.02);

ALTER TABLE im_user_conversation_sync_point
    SET (fillfactor = 70, autovacuum_vacuum_scale_factor = 0.02);

ALTER TABLE im_device_conversation_delivery
    SET (fillfactor = 70, autovacuum_vacuum_scale_factor = 0.02);

ALTER TABLE im_control_event_cursor
    SET (fillfactor = 70, autovacuum_vacuum_scale_factor = 0.02);

ALTER TABLE im_conversation_version_cursor
    SET (fillfactor = 70, autovacuum_vacuum_scale_factor = 0.01);

ALTER TABLE im_conversation_version_log
    SET (autovacuum_vacuum_scale_factor = 0.01);

ALTER TABLE im_control_event
    SET (fillfactor = 75, autovacuum_vacuum_scale_factor = 0.01);

ALTER TABLE im_control_event_target
    SET (autovacuum_vacuum_scale_factor = 0.01);
