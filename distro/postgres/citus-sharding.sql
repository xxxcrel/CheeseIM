-- CheeseIM PostgreSQL + Citus 物理水平分片脚本（完全兼容 jOOQ 主键与 ON CONFLICT 语义）。
-- 前置条件：先执行 distro/postgres/schema-history.sql，并在协调节点安装 citus 扩展。
-- 用法：psql "$POSTGRES_HISTORY_URI" -f distro/postgres/citus-sharding.sql
--
-- 说明：
-- 1. im_message_history、im_message_id_mapping、im_message_mutation 与 im_conversation_sequence
--    均以 conversation_id 为分布键共置（colocated），
--    完整保留既有主键 (conversation_id, seq)、(conversation_id, sender_id, client_msg_id) 与 (conversation_id)，
--    历史原子分号事务、jOOQ ON CONFLICT 幂等批写与单会话历史查询均精准路由至单一分片节点。
-- 2. 单会话历史超过保留期（如 180 天）可通过外部归档作业按 created_at 导出 Parquet/S3 后分批清理。

CREATE EXTENSION IF NOT EXISTS citus;

SELECT create_distributed_table('im_message_history', 'conversation_id', shard_count => 64);
SELECT create_distributed_table(
    'im_message_id_mapping',
    'conversation_id',
    colocate_with => 'im_message_history'
);
SELECT create_distributed_table(
    'im_message_mutation',
    'conversation_id',
    colocate_with => 'im_message_history'
);
SELECT create_distributed_table(
    'im_conversation_sequence',
    'conversation_id',
    colocate_with => 'im_message_history'
);
