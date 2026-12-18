-- CheeseIM 运维管理中心（ops-center）PostgreSQL 建表脚本。
-- 仅使用标准 SQL 类型子集（VARCHAR/TEXT/INTEGER/BIGINT/BOOLEAN），单测兼容 H2 PostgreSQL 模式。
-- 用法：psql "$POSTGRES_URI" -f distro/postgres/schema-ops.sql

CREATE SCHEMA IF NOT EXISTS cheeseim_ops;

-- 1. 运维写操作强审计表（status: 1=PENDING, 2=SUCCEEDED, 3=FAILED；定期清理超过 90 天记录）
CREATE TABLE IF NOT EXISTS cheeseim_ops.ops_audit_log (
    audit_id         VARCHAR(64)  NOT NULL,
    operator_name    VARCHAR(64)  NOT NULL,
    capability       VARCHAR(64)  NOT NULL,
    target_type      VARCHAR(32)  NOT NULL,
    target_id        VARCHAR(256) NOT NULL,
    params_json      TEXT         NOT NULL,
    reason           VARCHAR(512),
    status           INTEGER      NOT NULL DEFAULT 1,
    error_message    VARCHAR(512),
    created_at       BIGINT       NOT NULL,
    completed_at     BIGINT,
    PRIMARY KEY (audit_id)
);

CREATE INDEX IF NOT EXISTS idx_ops_audit_created
    ON cheeseim_ops.ops_audit_log (created_at DESC);

CREATE INDEX IF NOT EXISTS idx_ops_audit_target
    ON cheeseim_ops.ops_audit_log (target_type, target_id, created_at DESC);

-- 2. 动态配置不可变版本表（status: 1=PUBLISHING, 2=PUBLISHED, 3=FAILED）
CREATE TABLE IF NOT EXISTS cheeseim_ops.ops_runtime_config_version (
    module_key       VARCHAR(32)  NOT NULL,
    version          BIGINT       NOT NULL,
    snapshot_json    TEXT         NOT NULL,
    diff_json        TEXT         NOT NULL,
    status           INTEGER      NOT NULL DEFAULT 1,
    operator_name    VARCHAR(64)  NOT NULL,
    reason           VARCHAR(512) NOT NULL,
    created_at       BIGINT       NOT NULL,
    published_at     BIGINT,
    PRIMARY KEY (module_key, version)
);

-- 3. 消息内容过滤规则明细表（match_type: 1=KEYWORD, 2=REGEX；action: 1=BLOCK, 2=MARK）
CREATE TABLE IF NOT EXISTS cheeseim_ops.ops_filter_rule (
    rule_id          VARCHAR(64)  NOT NULL,
    match_type       INTEGER      NOT NULL,
    pattern          TEXT         NOT NULL,
    action           INTEGER      NOT NULL,
    scope_type       INTEGER      NOT NULL DEFAULT 1,
    scope_value      VARCHAR(128),
    enabled          BOOLEAN      NOT NULL DEFAULT TRUE,
    operator_name    VARCHAR(64)  NOT NULL,
    updated_at       BIGINT       NOT NULL,
    PRIMARY KEY (rule_id)
);

-- 4. 过滤规则集发布版本历史表（status: 1=PUBLISHING, 2=PUBLISHED, 3=FAILED）
CREATE TABLE IF NOT EXISTS cheeseim_ops.ops_filter_rule_version (
    version          BIGINT       NOT NULL,
    rule_count       INTEGER      NOT NULL,
    regex_count      INTEGER      NOT NULL,
    snapshot_json    TEXT         NOT NULL,
    status           INTEGER      NOT NULL DEFAULT 1,
    operator_name    VARCHAR(64)  NOT NULL,
    reason           VARCHAR(512) NOT NULL,
    created_at       BIGINT       NOT NULL,
    published_at     BIGINT,
    PRIMARY KEY (version)
);
