#!/usr/bin/env bash
# 持久消息、单聊会话送达（im_user_conversation_sync_point.delivered_seq）与已读快照/群成员授权（im_user_conversation_sync_point + im_group_member）核账。
set -euo pipefail
summary="${1:?用法: verify-postgres.sh summary.json}"
psql_bin="${PSQL_BIN:-$(command -v psql || true)}"
if [[ -z "$psql_bin" && -x /opt/homebrew/opt/postgresql@17/bin/psql ]]; then
  psql_bin=/opt/homebrew/opt/postgresql@17/bin/psql
fi
if ! command -v jq >/dev/null; then
  echo 'conservation=ERROR (需要 jq)'
  exit 2
fi
pg_jdbc_jar=""
if [[ -z "$psql_bin" || ! -x "$psql_bin" ]]; then
  pg_jdbc_jar="$(find "${HOME}/.gradle/caches" -name "postgresql-*.jar" ! -name "*-sources.jar" ! -name "*-javadoc.jar" 2>/dev/null | sort -V | tail -n 1 || true)"
  if [[ -z "$pg_jdbc_jar" ]] || ! command -v java >/dev/null; then
    echo 'conservation=ERROR (需要 psql，或 java + 本地 Gradle 缓存的 postgresql JDBC jar)'
    exit 2
  fi
fi

prefix="$(jq -er '.clientMsgIdPrefix | select(type=="string" and length>0)' "$summary")"
accepted="$(jq -er '.brokerAccepted | select(type=="number" and .>=0 and .==floor)' "$summary")"
scenario="$(jq -r '.scenario // "direct"' "$summary")"
group_id_1="$(jq -r '.group.groupId // .superGroup.groupId // .mixed.normalGroup.groupId // empty' "$summary")"
group_id_2="$(jq -r '.mixed.superGroup.groupId // empty' "$summary")"
delivery_ack_sent="$(jq -r '.deliveryAckSent // 0' "$summary")"
delivery_ack_processed="$(jq -r '.deliveryAckProcessed // 0' "$summary")"
read_ack_sent="$(jq -r '.readAckSent // 0' "$summary")"
read_ack_processed="$(jq -r '.readAckProcessed // 0' "$summary")"
group_read_active="$(jq -r '.group.groupReadActiveReaders // .groupReadActiveReaders // 0' "$summary")"
group_read_matched="$(jq -r '.group.readAckMatchedReaders // 0' "$summary")"
group_read_proc_max="$(jq -r '.group.readProcessedMaxSeq // 0' "$summary")"

gconv1=""
gconv2=""
if [[ -n "$group_id_1" ]]; then
  gconv1="g:${group_id_1}"
fi
if [[ -n "$group_id_2" ]]; then
  gconv2="g:${group_id_2}"
fi

pg_url="${CHEESEIM_POSTGRES_URL:-jdbc:postgresql://127.0.0.1:5432/cheese_im}"
pg_user="${CHEESEIM_POSTGRES_USERNAME:-$(whoami)}"
pg_pass="${CHEESEIM_POSTGRES_PASSWORD:-}"

echo "storage=postgres"
echo "scenario=$scenario"
echo "clientMsgIdPrefix=$prefix"
echo "client_brokerAccepted=$accepted"

# 单一快照核对消息历史、幂等映射、本批群设备送达零行约束与已读/成员授权一致性。
read -r -d '' audit_sql <<'SQL' || true
WITH h AS (
    SELECT conversation_id, sender_id, client_msg_id, server_msg_id, seq
    FROM im_message_history
    WHERE starts_with(client_msg_id, ?)
      AND substr(client_msg_id, length(?) + 1) ~ '^[0-9]+$'
), m AS (
    SELECT conversation_id, sender_id, client_msg_id, server_msg_id, seq
    FROM im_message_id_mapping
    WHERE starts_with(client_msg_id, ?)
      AND substr(client_msg_id, length(?) + 1) ~ '^[0-9]+$'
), msg_stats AS (
    SELECT count(h.seq) AS history_cnt,
           count(m.seq) AS mapping_cnt,
           count(*) FILTER (WHERE h.seq IS NULL OR m.seq IS NULL) AS unmatched_cnt,
           count(DISTINCT h.server_msg_id) AS unique_id_cnt
    FROM h FULL JOIN m USING (conversation_id, sender_id, client_msg_id, server_msg_id, seq)
), group_convs AS (
    SELECT DISTINCT conversation_id
    FROM (
        SELECT conversation_id FROM h WHERE NOT starts_with(conversation_id, 's:')
        UNION ALL
        SELECT NULLIF(?, '')
        UNION ALL
        SELECT NULLIF(?, '')
    ) t
    WHERE conversation_id IS NOT NULL AND conversation_id <> ''
), single_convs AS (
    SELECT DISTINCT conversation_id
    FROM h
    WHERE starts_with(conversation_id, 's:')
), group_deliv AS (
    SELECT count(*) FILTER (WHERE sp.delivered_seq > 0) AS cnt
    FROM im_user_conversation_sync_point sp
    JOIN group_convs gc USING (conversation_id)
), group_read AS (
    SELECT count(*) FILTER (WHERE sp.read_seq > 0) AS read_rows,
           coalesce(min(sp.read_seq) FILTER (WHERE sp.read_seq > 0), 0) AS min_read_seq,
           coalesce(max(sp.read_seq) FILTER (WHERE sp.read_seq > 0), 0) AS max_read_seq,
           count(*) FILTER (
               WHERE sp.read_seq > 0
                 AND starts_with(sp.conversation_id, 'g:')
                 AND gm.user_id IS NULL
           ) AS unauthorized_rows,
           count(*) FILTER (
               WHERE sp.read_seq > coalesce((
                   SELECT max(ih.seq)
                   FROM im_message_history ih
                   WHERE ih.conversation_id = sp.conversation_id
               ), 0)
           ) AS overflow_rows
    FROM im_user_conversation_sync_point sp
    JOIN group_convs gc USING (conversation_id)
    LEFT JOIN im_group_member gm
      ON starts_with(sp.conversation_id, 'g:')
     AND gm.group_id = substr(sp.conversation_id, 3)
     AND gm.user_id = sp.user_id
), single_deliv AS (
    SELECT count(*) FILTER (WHERE sp.delivered_seq > 0) AS cnt,
           coalesce(max(sp.delivered_seq) FILTER (WHERE sp.delivered_seq > 0), 0) AS max_seq
    FROM im_user_conversation_sync_point sp
    JOIN single_convs sc USING (conversation_id)
), single_read AS (
    SELECT count(*) FILTER (WHERE sp.read_seq > 0) AS cnt,
           coalesce(max(sp.read_seq) FILTER (WHERE sp.read_seq > 0), 0) AS max_seq
    FROM im_user_conversation_sync_point sp
    JOIN single_convs sc USING (conversation_id)
)
SELECT msg_stats.history_cnt,
       msg_stats.mapping_cnt,
       msg_stats.unmatched_cnt,
       msg_stats.unique_id_cnt,
       group_deliv.cnt,
       group_read.read_rows,
       group_read.min_read_seq,
       group_read.max_read_seq,
       group_read.unauthorized_rows,
       group_read.overflow_rows,
       single_deliv.cnt,
       single_deliv.max_seq,
       single_read.cnt,
       single_read.max_seq
FROM msg_stats, group_deliv, group_read, single_deliv, single_read
SQL

run_audit_query() {
  if [[ -n "$psql_bin" && -x "$psql_bin" ]]; then
    PGCONNECT_TIMEOUT=5 PGPASSWORD="$pg_pass" "$psql_bin" \
      -X -w -qAt -v ON_ERROR_STOP=1 \
      -v prefix="$prefix" -v gconv1="$gconv1" -v gconv2="$gconv2" \
      -U "$pg_user" -d "${pg_url#jdbc:}" <<'SQL'
WITH h AS (
    SELECT conversation_id, sender_id, client_msg_id, server_msg_id, seq
    FROM im_message_history
    WHERE starts_with(client_msg_id, :'prefix')
      AND substr(client_msg_id, length(:'prefix') + 1) ~ '^[0-9]+$'
), m AS (
    SELECT conversation_id, sender_id, client_msg_id, server_msg_id, seq
    FROM im_message_id_mapping
    WHERE starts_with(client_msg_id, :'prefix')
      AND substr(client_msg_id, length(:'prefix') + 1) ~ '^[0-9]+$'
), msg_stats AS (
    SELECT count(h.seq) AS history_cnt,
           count(m.seq) AS mapping_cnt,
           count(*) FILTER (WHERE h.seq IS NULL OR m.seq IS NULL) AS unmatched_cnt,
           count(DISTINCT h.server_msg_id) AS unique_id_cnt
    FROM h FULL JOIN m USING (conversation_id, sender_id, client_msg_id, server_msg_id, seq)
), group_convs AS (
    SELECT DISTINCT conversation_id
    FROM (
        SELECT conversation_id FROM h WHERE NOT starts_with(conversation_id, 's:')
        UNION ALL
        SELECT NULLIF(:'gconv1', '')
        UNION ALL
        SELECT NULLIF(:'gconv2', '')
    ) t
    WHERE conversation_id IS NOT NULL AND conversation_id <> ''
), single_convs AS (
    SELECT DISTINCT conversation_id
    FROM h
    WHERE starts_with(conversation_id, 's:')
), group_deliv AS (
    SELECT count(*) FILTER (WHERE sp.delivered_seq > 0) AS cnt
    FROM im_user_conversation_sync_point sp
    JOIN group_convs gc USING (conversation_id)
), group_read AS (
    SELECT count(*) FILTER (WHERE sp.read_seq > 0) AS read_rows,
           coalesce(min(sp.read_seq) FILTER (WHERE sp.read_seq > 0), 0) AS min_read_seq,
           coalesce(max(sp.read_seq) FILTER (WHERE sp.read_seq > 0), 0) AS max_read_seq,
           count(*) FILTER (
               WHERE sp.read_seq > 0
                 AND starts_with(sp.conversation_id, 'g:')
                 AND gm.user_id IS NULL
           ) AS unauthorized_rows,
           count(*) FILTER (
               WHERE sp.read_seq > coalesce((
                   SELECT max(ih.seq)
                   FROM im_message_history ih
                   WHERE ih.conversation_id = sp.conversation_id
               ), 0)
           ) AS overflow_rows
    FROM im_user_conversation_sync_point sp
    JOIN group_convs gc USING (conversation_id)
    LEFT JOIN im_group_member gm
      ON starts_with(sp.conversation_id, 'g:')
     AND gm.group_id = substr(sp.conversation_id, 3)
     AND gm.user_id = sp.user_id
), single_deliv AS (
    SELECT count(*) FILTER (WHERE sp.delivered_seq > 0) AS cnt,
           coalesce(max(sp.delivered_seq) FILTER (WHERE sp.delivered_seq > 0), 0) AS max_seq
    FROM im_user_conversation_sync_point sp
    JOIN single_convs sc USING (conversation_id)
), single_read AS (
    SELECT count(*) FILTER (WHERE sp.read_seq > 0) AS cnt,
           coalesce(max(sp.read_seq) FILTER (WHERE sp.read_seq > 0), 0) AS max_seq
    FROM im_user_conversation_sync_point sp
    JOIN single_convs sc USING (conversation_id)
)
SELECT msg_stats.history_cnt,
       msg_stats.mapping_cnt,
       msg_stats.unmatched_cnt,
       msg_stats.unique_id_cnt,
       group_deliv.cnt,
       group_read.read_rows,
       group_read.min_read_seq,
       group_read.max_read_seq,
       group_read.unauthorized_rows,
       group_read.overflow_rows,
       single_deliv.cnt,
       single_deliv.max_seq,
       single_read.cnt,
       single_read.max_seq
FROM msg_stats, group_deliv, group_read, single_deliv, single_read;
SQL
    return $?
  fi
  local jdbc_url="$pg_url"
  if [[ "$jdbc_url" != jdbc:* ]]; then
    jdbc_url="jdbc:${jdbc_url}"
  fi
  local java_src
  java_src="$(mktemp "${TMPDIR:-/tmp}/verify-pg-XXXXXX.java")"
  trap 'rm -f "$java_src"' RETURN
  cat > "$java_src" <<'JAVA'
import java.sql.*;
public class VerifyPgAudit {
    public static void main(String[] args) throws Exception {
        String url = args[0], user = args[1], pass = args[2];
        String prefix = args[3], g1 = args[4], g2 = args[5];
        String sql = System.getenv("AUDIT_SQL");
        DriverManager.setLoginTimeout(5);
        try (Connection c = DriverManager.getConnection(url, user, pass);
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, prefix);
            ps.setString(2, prefix);
            ps.setString(3, prefix);
            ps.setString(4, prefix);
            ps.setString(5, g1);
            ps.setString(6, g2);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("empty audit result");
                }
                StringBuilder sb = new StringBuilder();
                int cols = rs.getMetaData().getColumnCount();
                for (int i = 1; i <= cols; i++) {
                    if (i > 1) sb.append('|');
                    sb.append(rs.getLong(i));
                }
                System.out.println(sb);
            }
        }
    }
}
JAVA
  AUDIT_SQL="$audit_sql" java -cp "$pg_jdbc_jar" "$java_src" "$jdbc_url" "$pg_user" "$pg_pass" "$prefix" "$gconv1" "$gconv2"
}

if ! row="$(run_audit_query)"; then
  echo 'conservation=ERROR (PostgreSQL 查询失败)'
  exit 2
fi

IFS='|' read -r history mapping unmatched unique_ids \
  group_deliv_rows group_read_rows group_read_min_seq group_read_max_seq \
  group_read_unauth group_read_overflow \
  single_deliv_rows single_deliv_max_seq single_read_rows single_read_max_seq <<< "$row"

echo "pg_im_message_history=$history"
echo "pg_im_message_id_mapping=$mapping"
echo "pg_unmatched=$unmatched"
echo "pg_unique_server_msg_id=$unique_ids"
echo "pg_group_delivery_rows=$group_deliv_rows"
echo "pg_group_read_rows=$group_read_rows"
echo "pg_group_read_min_seq=$group_read_min_seq"
echo "pg_group_read_max_seq=$group_read_max_seq"
echo "pg_group_read_unauthorized=$group_read_unauth"
echo "pg_group_read_overflow=$group_read_overflow"
echo "pg_single_delivery_rows=$single_deliv_rows"
echo "pg_single_delivery_max_seq=$single_deliv_max_seq"
echo "pg_single_read_rows=$single_read_rows"
echo "pg_single_read_max_seq=$single_read_max_seq"

status="PASS"
if [[ "$history|$mapping|$unmatched|$unique_ids" != "$accepted|$accepted|0|$accepted" ]]; then
  echo "audit_error=history_mapping_mismatch"
  status="MISMATCH"
fi

case "$scenario" in
  normal-group|super-group|mixed)
    if (( group_deliv_rows != 0 )); then
      echo "audit_error=group_delivery_rows_nonzero ($group_deliv_rows)"
      status="MISMATCH"
    fi
    if (( group_read_unauth != 0 )); then
      echo "audit_error=group_read_unauthorized ($group_read_unauth)"
      status="MISMATCH"
    fi
    if (( group_read_overflow != 0 )); then
      echo "audit_error=group_read_overflow ($group_read_overflow)"
      status="MISMATCH"
    fi
    ;;
esac

if [[ "$scenario" == "normal-group" ]]; then
  if (( group_read_active > 0 && read_ack_processed > 0 )); then
    if (( group_read_rows <= 0 || group_read_rows < group_read_matched )); then
      echo "audit_error=group_read_rows_insufficient (rows=$group_read_rows matched=$group_read_matched)"
      status="MISMATCH"
    fi
    if (( group_read_proc_max > 0 && group_read_max_seq < group_read_proc_max )); then
      echo "audit_error=group_read_watermark_behind (pg=$group_read_max_seq client=$group_read_proc_max)"
      status="MISMATCH"
    fi
  elif (( group_read_active == 0 && read_ack_sent == 0 && group_read_rows != 0 )); then
    echo "audit_error=unexpected_group_read_rows ($group_read_rows)"
    status="MISMATCH"
  fi
elif [[ "$scenario" == "super-group" ]]; then
  if (( read_ack_processed > 0 && group_read_rows <= 0 )); then
    echo "audit_error=super_group_missing_read_rows"
    status="MISMATCH"
  elif (( read_ack_sent == 0 && group_read_rows != 0 )); then
    echo "audit_error=unexpected_super_group_read_rows ($group_read_rows)"
    status="MISMATCH"
  fi
fi

if [[ "$scenario" == "direct" || "$scenario" == "mixed" ]]; then
  if (( delivery_ack_processed > 0 && single_deliv_rows <= 0 )); then
    echo "audit_error=missing_direct_delivery_rows (client_processed=$delivery_ack_processed)"
    status="MISMATCH"
  fi
  if [[ "$scenario" == "direct" ]] && (( read_ack_processed > 0 && single_read_rows <= 0 )); then
    echo "audit_error=missing_direct_read_rows (client_processed=$read_ack_processed)"
    status="MISMATCH"
  fi
  if [[ "$scenario" == "mixed" ]] && (( read_ack_processed > 0 && (single_read_rows + group_read_rows) <= 0 )); then
    echo "audit_error=missing_mixed_read_rows (client_processed=$read_ack_processed)"
    status="MISMATCH"
  fi
fi

echo "conservation=$status"
if [[ "$status" != "PASS" ]]; then
  exit 1
fi
