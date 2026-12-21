-- CheeseIM 百万 DAU MySQL 8.0+ 声明式分区建表脚本（兼容 InnoDB 聚簇主键）。
-- 用法：mysql -h "$MYSQL_HOST" -u "$MYSQL_USER" -p "$MYSQL_DB" < distro/mysql/schema-history-partitioned.sql
--
-- 分区策略说明：
-- im_message_history / im_message_id_mapping 按 conversation_id 声明 32 路 KEY 分区，
-- 完整保留既有聚簇主键并兼容 INSERT ... ON DUPLICATE KEY UPDATE，热查询直接剪枝至单个分区。

CREATE TABLE IF NOT EXISTS im_message_history (
    conversation_id   VARCHAR(128) NOT NULL COMMENT '会话ID',
    seq               BIGINT       NOT NULL COMMENT '会话内消息序号',
    client_msg_id     VARCHAR(128) COMMENT '客户端消息ID',
    server_msg_id     VARCHAR(128) NOT NULL COMMENT '服务端消息ID',
    sender_id         VARCHAR(128) NOT NULL COMMENT '发送人ID',
    sender_name       VARCHAR(256) COMMENT '发送人名称',
    receiver_id       VARCHAR(128) COMMENT '接收人ID',
    group_id          VARCHAR(128) COMMENT '群ID',
    session_type      INT COMMENT '会话类型',
    content_type      INT COMMENT '内容类型',
    content           LONGBLOB COMMENT '消息正文',
    send_time         BIGINT COMMENT '发送时间',
    create_time       BIGINT COMMENT '消息创建时间',
    status            INT COMMENT '消息状态',
    platform_type     INT COMMENT '发送端平台',
    unique_id         VARCHAR(128) COMMENT '外部业务唯一标识',
    source            INT COMMENT '消息来源',
    need_unread_count  BOOLEAN      NOT NULL DEFAULT TRUE COMMENT '是否计入未读',
    membership_version BIGINT       NOT NULL DEFAULT 0 COMMENT '群消息入站时的成员关系版本（非群会话为 0）',
    options_json       TEXT COMMENT '消息选项',
    attributes_json   TEXT COMMENT '扩展属性',
    created_at        BIGINT       NOT NULL DEFAULT 0 COMMENT '入库时间',
    PRIMARY KEY (conversation_id, seq),
    KEY idx_im_msg_history_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='会话消息历史'
PARTITION BY KEY (conversation_id) PARTITIONS 32;

CREATE TABLE IF NOT EXISTS im_message_id_mapping (
    conversation_id     VARCHAR(128) NOT NULL COMMENT '会话ID',
    sender_id           VARCHAR(128) NOT NULL COMMENT '发送人ID',
    client_msg_id       VARCHAR(128) NOT NULL COMMENT '客户端消息ID',
    server_msg_id       VARCHAR(128) NOT NULL COMMENT '服务端消息ID',
    seq                 BIGINT       NOT NULL COMMENT '会话内消息序号',
    send_time           BIGINT COMMENT '发送时间',
    payload_fingerprint VARCHAR(128) COMMENT '规范业务载荷指纹',
    created_at          BIGINT       NOT NULL DEFAULT 0 COMMENT '入库时间',
    PRIMARY KEY (conversation_id, sender_id, client_msg_id),
    KEY idx_im_msg_mapping_server_msg_id (server_msg_id),
    KEY idx_im_msg_mapping_conv_seq (conversation_id, seq),
    KEY idx_im_msg_mapping_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='客户端消息与服务端消息的幂等映射'
PARTITION BY KEY (conversation_id) PARTITIONS 32;

CREATE TABLE IF NOT EXISTS im_attachment_metadata (
    attachment_id   VARCHAR(128) NOT NULL COMMENT '附件ID',
    conversation_id VARCHAR(128) NOT NULL COMMENT '会话ID',
    server_msg_id   VARCHAR(128) NOT NULL COMMENT '服务端消息ID',
    client_msg_id   VARCHAR(128) COMMENT '客户端消息ID',
    seq             BIGINT COMMENT '会话内消息序号',
    sender_id       VARCHAR(128) COMMENT '发送人ID',
    content_type    INT COMMENT '内容类型',
    send_time       BIGINT COMMENT '发送时间',
    created_at      BIGINT       NOT NULL DEFAULT 0 COMMENT '入库时间',
    PRIMARY KEY (attachment_id),
    KEY idx_im_attachment_conv_created (conversation_id, created_at),
    KEY idx_im_attachment_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='消息附件索引';

CREATE TABLE IF NOT EXISTS im_message_mutation (
    mutation_id        VARCHAR(160) NOT NULL COMMENT '变更ID',
    server_msg_id      VARCHAR(128) NOT NULL COMMENT '服务端消息ID',
    conversation_id    VARCHAR(128) NOT NULL COMMENT '会话ID',
    mutation_type      INT          NOT NULL COMMENT '变更类型',
    operator_user_id   VARCHAR(128) COMMENT '操作人ID',
    operator_name      VARCHAR(256) COMMENT '操作人名称',
    target_sender_id   VARCHAR(128) COMMENT '原发送人ID',
    target_sender_name VARCHAR(256) COMMENT '原发送人名称',
    reason             VARCHAR(512) COMMENT '变更原因',
    mutation_version   BIGINT COMMENT '变更版本号',
    created_at         BIGINT       NOT NULL DEFAULT 0 COMMENT '变更时间',
    PRIMARY KEY (conversation_id, mutation_id),
    KEY idx_im_msg_mutation_id (mutation_id),
    KEY idx_im_msg_mutation_conv_created (conversation_id, created_at, mutation_id),
    KEY idx_im_msg_mutation_server_type (server_msg_id, mutation_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='消息变更记录';

CREATE TABLE IF NOT EXISTS im_conversation_sequence (
    conversation_id VARCHAR(128) NOT NULL COMMENT '会话ID',
    max_seq         BIGINT       NOT NULL DEFAULT 0 COMMENT '已提交会话序号上界',
    min_seq         BIGINT       NOT NULL DEFAULT 0 COMMENT '会话序号下界',
    PRIMARY KEY (conversation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='会话序号分配';
