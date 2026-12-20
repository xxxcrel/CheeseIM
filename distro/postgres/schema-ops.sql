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

COMMENT ON TABLE cheeseim_ops.ops_audit_log IS '运维操作审计';
COMMENT ON COLUMN cheeseim_ops.ops_audit_log.audit_id IS '审计记录ID';
COMMENT ON COLUMN cheeseim_ops.ops_audit_log.operator_name IS '操作人';
COMMENT ON COLUMN cheeseim_ops.ops_audit_log.capability IS '操作权限';
COMMENT ON COLUMN cheeseim_ops.ops_audit_log.target_type IS '操作对象类型';
COMMENT ON COLUMN cheeseim_ops.ops_audit_log.target_id IS '操作对象ID';
COMMENT ON COLUMN cheeseim_ops.ops_audit_log.params_json IS '操作参数';
COMMENT ON COLUMN cheeseim_ops.ops_audit_log.reason IS '操作原因';
COMMENT ON COLUMN cheeseim_ops.ops_audit_log.status IS '执行状态';
COMMENT ON COLUMN cheeseim_ops.ops_audit_log.error_message IS '错误信息';
COMMENT ON COLUMN cheeseim_ops.ops_audit_log.created_at IS '创建时间';
COMMENT ON COLUMN cheeseim_ops.ops_audit_log.completed_at IS '完成时间';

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

COMMENT ON TABLE cheeseim_ops.ops_runtime_config_version IS '运行配置版本';
COMMENT ON COLUMN cheeseim_ops.ops_runtime_config_version.module_key IS '模块标识';
COMMENT ON COLUMN cheeseim_ops.ops_runtime_config_version.version IS '配置版本号';
COMMENT ON COLUMN cheeseim_ops.ops_runtime_config_version.snapshot_json IS '配置快照';
COMMENT ON COLUMN cheeseim_ops.ops_runtime_config_version.diff_json IS '配置差异';
COMMENT ON COLUMN cheeseim_ops.ops_runtime_config_version.status IS '发布状态';
COMMENT ON COLUMN cheeseim_ops.ops_runtime_config_version.operator_name IS '操作人';
COMMENT ON COLUMN cheeseim_ops.ops_runtime_config_version.reason IS '变更原因';
COMMENT ON COLUMN cheeseim_ops.ops_runtime_config_version.created_at IS '创建时间';
COMMENT ON COLUMN cheeseim_ops.ops_runtime_config_version.published_at IS '发布时间';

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

COMMENT ON TABLE cheeseim_ops.ops_filter_rule IS '过滤规则';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule.rule_id IS '规则ID';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule.match_type IS '匹配方式';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule.pattern IS '匹配表达式';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule.action IS '命中动作';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule.scope_type IS '作用域类型';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule.scope_value IS '作用域取值';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule.enabled IS '是否启用';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule.operator_name IS '操作人';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule.updated_at IS '更新时间';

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

COMMENT ON TABLE cheeseim_ops.ops_filter_rule_version IS '过滤规则发布版本';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule_version.version IS '版本号';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule_version.rule_count IS '规则总数';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule_version.regex_count IS '正则规则数';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule_version.snapshot_json IS '规则快照';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule_version.status IS '发布状态';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule_version.operator_name IS '操作人';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule_version.reason IS '发布原因';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule_version.created_at IS '创建时间';
COMMENT ON COLUMN cheeseim_ops.ops_filter_rule_version.published_at IS '发布时间';
