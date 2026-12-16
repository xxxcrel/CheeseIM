-- CheeseIM 百万 DAU MySQL 8.0+ 声明式分区建表脚本（兼容 InnoDB 聚簇主键）。
-- 用法：mysql -h "$MYSQL_HOST" -u "$MYSQL_USER" -p "$MYSQL_DB" < distro/mysql/schema-history-partitioned.sql
--
-- 分区策略说明：
-- im_message_history / im_message_id_mapping 按 conversation_id 声明 32 路 KEY 分区，
-- 完整保留既有聚簇主键并兼容 INSERT ... ON DUPLICATE KEY UPDATE，热查询直接剪枝至单个分区。

CREATE TABLE IF NOT EXISTS im_message_history (
    conversation_id   VARCHAR(128) NOT NULL,
    seq               BIGINT       NOT NULL,
    client_msg_id     VARCHAR(128),
    server_msg_id     VARCHAR(128) NOT NULL,
    sender_id         VARCHAR(128) NOT NULL,
    sender_name       VARCHAR(256),
    receiver_id       VARCHAR(128),
    group_id          VARCHAR(128),
    session_type      INT,
    content_type      INT,
    content           LONGBLOB,
    send_time         BIGINT,
    create_time       BIGINT,
    status            INT,
    platform_type     INT,
    unique_id         VARCHAR(128),
    source            INT,
    need_unread_count BOOLEAN      NOT NULL DEFAULT TRUE,
    options_json      TEXT,
    attributes_json   TEXT,
    created_at        BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (conversation_id, seq),
    KEY idx_im_msg_history_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
PARTITION BY KEY (conversation_id) PARTITIONS 32;

CREATE TABLE IF NOT EXISTS im_message_id_mapping (
    conversation_id VARCHAR(128) NOT NULL,
    sender_id       VARCHAR(128) NOT NULL,
    client_msg_id   VARCHAR(128) NOT NULL,
    server_msg_id   VARCHAR(128) NOT NULL,
    seq             BIGINT       NOT NULL,
    send_time       BIGINT,
    created_at      BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (conversation_id, sender_id, client_msg_id),
    KEY idx_im_msg_mapping_server_msg_id (server_msg_id),
    KEY idx_im_msg_mapping_conv_seq (conversation_id, seq),
    KEY idx_im_msg_mapping_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
PARTITION BY KEY (conversation_id) PARTITIONS 32;

CREATE TABLE IF NOT EXISTS im_attachment_metadata (
    attachment_id   VARCHAR(128) NOT NULL,
    conversation_id VARCHAR(128) NOT NULL,
    server_msg_id   VARCHAR(128) NOT NULL,
    client_msg_id   VARCHAR(128),
    seq             BIGINT,
    sender_id       VARCHAR(128),
    content_type    INT,
    send_time       BIGINT,
    created_at      BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (attachment_id),
    KEY idx_im_attachment_conv_created (conversation_id, created_at),
    KEY idx_im_attachment_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS im_message_mutation (
    mutation_id        VARCHAR(160) NOT NULL,
    server_msg_id      VARCHAR(128) NOT NULL,
    conversation_id    VARCHAR(128) NOT NULL,
    mutation_type      INT          NOT NULL,
    operator_user_id   VARCHAR(128),
    operator_name      VARCHAR(256),
    target_sender_id   VARCHAR(128),
    target_sender_name VARCHAR(256),
    reason             VARCHAR(512),
    mutation_version   BIGINT,
    created_at         BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (conversation_id, mutation_id),
    KEY idx_im_msg_mutation_id (mutation_id),
    KEY idx_im_msg_mutation_conv_created (conversation_id, created_at, mutation_id),
    KEY idx_im_msg_mutation_server_type (server_msg_id, mutation_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
