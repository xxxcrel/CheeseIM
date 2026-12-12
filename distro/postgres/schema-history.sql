-- CheeseIM 消息历史 PostgreSQL 建表与索引脚本（幂等可执行）。
-- 用法：psql "$POSTGRES_URI" -f distro/postgres/schema-history.sql
-- 超大规模场景可将 im_message_history 按 conversation_id 做 HASH 分区或接入 Citus 分片。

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
    need_unread_count BOOLEAN      NOT NULL DEFAULT TRUE,
    options_json      TEXT,
    attributes_json   TEXT,
    created_at        TIMESTAMP WITH TIME ZONE  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (conversation_id, seq)
);

CREATE TABLE IF NOT EXISTS im_message_id_mapping (
    mapping_id      VARCHAR(384) NOT NULL,
    conversation_id VARCHAR(128) NOT NULL,
    sender_id       VARCHAR(128) NOT NULL,
    client_msg_id   VARCHAR(128) NOT NULL,
    server_msg_id   VARCHAR(128) NOT NULL,
    seq             BIGINT       NOT NULL,
    send_time       BIGINT,
    created_at      TIMESTAMP WITH TIME ZONE  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (mapping_id),
    CONSTRAINT uk_im_msg_mapping_conv_sender_client UNIQUE (conversation_id, sender_id, client_msg_id)
);

CREATE INDEX IF NOT EXISTS idx_im_msg_mapping_server_msg_id
    ON im_message_id_mapping (server_msg_id);

CREATE INDEX IF NOT EXISTS idx_im_msg_mapping_conv_seq
    ON im_message_id_mapping (conversation_id, seq);

CREATE TABLE IF NOT EXISTS im_attachment_metadata (
    attachment_id   VARCHAR(128) NOT NULL,
    conversation_id VARCHAR(128) NOT NULL,
    server_msg_id   VARCHAR(128) NOT NULL,
    client_msg_id   VARCHAR(128),
    seq             BIGINT,
    sender_id       VARCHAR(128),
    content_type    INTEGER,
    send_time       BIGINT,
    created_at      TIMESTAMP WITH TIME ZONE  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (attachment_id)
);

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
    created_at         TIMESTAMP WITH TIME ZONE  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (mutation_id)
);

CREATE INDEX IF NOT EXISTS idx_im_msg_mutation_conv_created
    ON im_message_mutation (conversation_id, created_at, mutation_id);
