-- CheeseIM 百万 DAU PostgreSQL 声明式分区建表脚本（PostgreSQL 16/17）。
-- 用法：psql "$POSTGRES_URI" -f distro/postgres/schema-history-partitioned.sql
--
-- 分区策略说明：
-- 1. im_message_history / im_message_id_mapping 按 conversation_id 声明 32 路 HASH 分区：
--    完整保留既定主键 (conversation_id, seq) 与 (conversation_id, sender_id, client_msg_id)，
--    完全兼容 jOOQ ON CONFLICT 幂等写；所有单会话热读/写精准剪枝至 1/32 子表，压降单 B-Tree 高度与 VACUUM 争用。
-- 2. 超大规模（>10 亿行/月）需配合 Citus 或应用层按 hash(conversation_id) 物理拆库，并经冷归档层沉降历史数据。

CREATE TABLE IF NOT EXISTS im_message_history (
    conversation_id   VARCHAR(128) NOT NULL,
    seq               BIGINT       NOT NULL,
    client_msg_id     VARCHAR(128),
    server_msg_id     VARCHAR(128) NOT NULL,
    sender_id         VARCHAR(128) NOT NULL,
    sender_name       VARCHAR(256),
    receiver_id       VARCHAR(128),
    group_id          VARCHAR(128),
    session_type      INTEGER,
    content_type      INTEGER,
    content           BYTEA,
    send_time         BIGINT,
    create_time       BIGINT,
    status            INTEGER,
    platform_type     INTEGER,
    unique_id         VARCHAR(128),
    source            INTEGER,
    need_unread_count  BOOLEAN      NOT NULL DEFAULT TRUE,
    membership_version BIGINT       NOT NULL DEFAULT 0,
    options_json       TEXT,
    attributes_json   TEXT,
    created_at        BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (conversation_id, seq)
) PARTITION BY HASH (conversation_id);

COMMENT ON TABLE im_message_history IS '会话消息历史';
COMMENT ON COLUMN im_message_history.conversation_id IS '会话ID';
COMMENT ON COLUMN im_message_history.seq IS '会话内消息序号';
COMMENT ON COLUMN im_message_history.client_msg_id IS '客户端消息ID';
COMMENT ON COLUMN im_message_history.server_msg_id IS '服务端消息ID';
COMMENT ON COLUMN im_message_history.sender_id IS '发送人ID';
COMMENT ON COLUMN im_message_history.sender_name IS '发送人名称';
COMMENT ON COLUMN im_message_history.receiver_id IS '接收人ID';
COMMENT ON COLUMN im_message_history.group_id IS '群ID';
COMMENT ON COLUMN im_message_history.session_type IS '会话类型';
COMMENT ON COLUMN im_message_history.content_type IS '内容类型';
COMMENT ON COLUMN im_message_history.content IS '消息正文';
COMMENT ON COLUMN im_message_history.send_time IS '发送时间';
COMMENT ON COLUMN im_message_history.create_time IS '消息创建时间';
COMMENT ON COLUMN im_message_history.status IS '消息状态';
COMMENT ON COLUMN im_message_history.platform_type IS '发送端平台';
COMMENT ON COLUMN im_message_history.unique_id IS '外部业务唯一标识';
COMMENT ON COLUMN im_message_history.source IS '消息来源';
COMMENT ON COLUMN im_message_history.need_unread_count IS '是否计入未读';
COMMENT ON COLUMN im_message_history.membership_version IS '群消息入站时的成员关系版本（非群会话为 0）';
COMMENT ON COLUMN im_message_history.options_json IS '消息选项';
COMMENT ON COLUMN im_message_history.attributes_json IS '扩展属性';
COMMENT ON COLUMN im_message_history.created_at IS '入库时间';

CREATE INDEX IF NOT EXISTS idx_im_msg_history_created
    ON im_message_history (created_at);

CREATE INDEX IF NOT EXISTS idx_im_msg_history_conv_server_msg
    ON im_message_history (conversation_id, server_msg_id);

CREATE TABLE IF NOT EXISTS im_message_id_mapping (
    conversation_id     VARCHAR(128) NOT NULL,
    sender_id           VARCHAR(128) NOT NULL,
    client_msg_id       VARCHAR(128) NOT NULL,
    server_msg_id       VARCHAR(128) NOT NULL,
    seq                 BIGINT       NOT NULL,
    send_time           BIGINT,
    payload_fingerprint VARCHAR(128),
    created_at          BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (conversation_id, sender_id, client_msg_id)
) PARTITION BY HASH (conversation_id);

COMMENT ON TABLE im_message_id_mapping IS '客户端消息与服务端消息的幂等映射';
COMMENT ON COLUMN im_message_id_mapping.conversation_id IS '会话ID';
COMMENT ON COLUMN im_message_id_mapping.sender_id IS '发送人ID';
COMMENT ON COLUMN im_message_id_mapping.client_msg_id IS '客户端消息ID';
COMMENT ON COLUMN im_message_id_mapping.server_msg_id IS '服务端消息ID';
COMMENT ON COLUMN im_message_id_mapping.seq IS '会话内消息序号';
COMMENT ON COLUMN im_message_id_mapping.send_time IS '发送时间';
COMMENT ON COLUMN im_message_id_mapping.payload_fingerprint IS '规范业务载荷指纹';
COMMENT ON COLUMN im_message_id_mapping.created_at IS '入库时间';

CREATE INDEX IF NOT EXISTS idx_im_msg_mapping_server_msg_id
    ON im_message_id_mapping (server_msg_id);

CREATE INDEX IF NOT EXISTS idx_im_msg_mapping_conv_seq
    ON im_message_id_mapping (conversation_id, seq);

CREATE INDEX IF NOT EXISTS idx_im_msg_mapping_created
    ON im_message_id_mapping (created_at);

DO $$
DECLARE
    i INT;
BEGIN
    FOR i IN 0..31 LOOP
        EXECUTE format(
            'CREATE TABLE IF NOT EXISTS im_message_history_p%s PARTITION OF im_message_history FOR VALUES WITH (MODULUS 32, REMAINDER %s)',
            lpad(i::text, 2, '0'), i
        );
        EXECUTE format(
            'CREATE TABLE IF NOT EXISTS im_message_id_mapping_p%s PARTITION OF im_message_id_mapping FOR VALUES WITH (MODULUS 32, REMAINDER %s)',
            lpad(i::text, 2, '0'), i
        );
    END LOOP;
END $$;

CREATE TABLE IF NOT EXISTS im_attachment_metadata (
    attachment_id   VARCHAR(128) NOT NULL,
    conversation_id VARCHAR(128) NOT NULL,
    server_msg_id   VARCHAR(128) NOT NULL,
    client_msg_id   VARCHAR(128),
    seq             BIGINT,
    sender_id       VARCHAR(128),
    content_type    INTEGER,
    send_time       BIGINT,
    created_at      BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (attachment_id)
);

COMMENT ON TABLE im_attachment_metadata IS '消息附件索引';
COMMENT ON COLUMN im_attachment_metadata.attachment_id IS '附件ID';
COMMENT ON COLUMN im_attachment_metadata.conversation_id IS '会话ID';
COMMENT ON COLUMN im_attachment_metadata.server_msg_id IS '服务端消息ID';
COMMENT ON COLUMN im_attachment_metadata.client_msg_id IS '客户端消息ID';
COMMENT ON COLUMN im_attachment_metadata.seq IS '会话内消息序号';
COMMENT ON COLUMN im_attachment_metadata.sender_id IS '发送人ID';
COMMENT ON COLUMN im_attachment_metadata.content_type IS '内容类型';
COMMENT ON COLUMN im_attachment_metadata.send_time IS '发送时间';
COMMENT ON COLUMN im_attachment_metadata.created_at IS '入库时间';

CREATE INDEX IF NOT EXISTS idx_im_attachment_conv_created
    ON im_attachment_metadata (conversation_id, created_at);

CREATE INDEX IF NOT EXISTS idx_im_attachment_created
    ON im_attachment_metadata (created_at);

CREATE TABLE IF NOT EXISTS im_message_mutation (
    mutation_id        VARCHAR(160) NOT NULL,
    server_msg_id      VARCHAR(128) NOT NULL,
    conversation_id    VARCHAR(128) NOT NULL,
    mutation_type      INTEGER      NOT NULL,
    operator_user_id   VARCHAR(128),
    operator_name      VARCHAR(256),
    target_sender_id   VARCHAR(128),
    target_sender_name VARCHAR(256),
    reason             VARCHAR(512),
    mutation_version   BIGINT,
    created_at         BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (conversation_id, mutation_id)
);

COMMENT ON TABLE im_message_mutation IS '消息变更记录';
COMMENT ON COLUMN im_message_mutation.mutation_id IS '变更ID';
COMMENT ON COLUMN im_message_mutation.server_msg_id IS '服务端消息ID';
COMMENT ON COLUMN im_message_mutation.conversation_id IS '会话ID';
COMMENT ON COLUMN im_message_mutation.mutation_type IS '变更类型';
COMMENT ON COLUMN im_message_mutation.operator_user_id IS '操作人ID';
COMMENT ON COLUMN im_message_mutation.operator_name IS '操作人名称';
COMMENT ON COLUMN im_message_mutation.target_sender_id IS '原发送人ID';
COMMENT ON COLUMN im_message_mutation.target_sender_name IS '原发送人名称';
COMMENT ON COLUMN im_message_mutation.reason IS '变更原因';
COMMENT ON COLUMN im_message_mutation.mutation_version IS '变更版本号';
COMMENT ON COLUMN im_message_mutation.created_at IS '变更时间';

CREATE INDEX IF NOT EXISTS idx_im_msg_mutation_id
    ON im_message_mutation (mutation_id);

CREATE INDEX IF NOT EXISTS idx_im_msg_mutation_conv_created
    ON im_message_mutation (conversation_id, created_at, mutation_id);

CREATE INDEX IF NOT EXISTS idx_im_msg_mutation_server_type
    ON im_message_mutation (server_msg_id, mutation_type);

CREATE TABLE IF NOT EXISTS im_conversation_sequence (
    conversation_id VARCHAR(128) NOT NULL,
    max_seq         BIGINT       NOT NULL DEFAULT 0,
    min_seq         BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (conversation_id)
);

COMMENT ON TABLE im_conversation_sequence IS '会话序号分配';
COMMENT ON COLUMN im_conversation_sequence.conversation_id IS '会话ID';
COMMENT ON COLUMN im_conversation_sequence.max_seq IS '已提交会话序号上界';
COMMENT ON COLUMN im_conversation_sequence.min_seq IS '会话序号下界';

ALTER TABLE im_conversation_sequence
    SET (fillfactor = 70, autovacuum_vacuum_scale_factor = 0.02);
