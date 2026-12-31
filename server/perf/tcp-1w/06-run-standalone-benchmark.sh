#!/usr/bin/env bash
# CheeseIM standard（5 独立微服务 JVM + Kafka KRaft + Consul + PG + Redis）完整压测编排脚本。
# 对齐 server/docs/architecture/BENCHMARKS.md 与 server/perf/CAPACITY_PLAN.md：
#   - s0  : 冒烟 + 预热 + 热路径 Redis 命令预算 + §20.3–20.5 同口径回归 (T0/warmup/S0_nodeliv/S0_deliv/G4_r10/G4_r30/G5_15/G5_20/G5_rampdown/G7_2k/R1_reconnect)
#   - 5w  : S1 5w 连接基线 (L1_5w / L2_5w / L4_5w / L5_5w / C_5w)
#   - 10w : S2 10w 单机摸顶探测 (L1_10w / L2_10w / C_10w，触及资源或门禁中止线自动留证停测)
#   - all : 顺序执行 s0 -> 5w -> 10w 并汇总 Markdown 报告。
#
# 用法：
#   bash server/perf/tcp-1w/06-run-standalone-benchmark.sh <s0|5w|10w|all> [case_filter]
#   说明：case_filter 支持单个用例名（如 L2_5w / C_5w / G4_r30）或逗号分隔列表（如 L2_5w,C_5w）。
# 可选环境变量（机器专属覆盖可放在 git-ignored 的 server/perf/tcp-1w/local.env，或由 BENCH_LOCAL_ENV 指定）：
#   BENCH_LOCAL_ENV=...               自定义本机覆盖文件（默认加载同目录 local.env）
#   BENCH_DB_NAME=cheese_im_std_xxx   隔离测试库名（默认按时间戳自动新建）
#   BENCH_AUTO_MW=false               是否自动拉起本机 PG/Redis/Consul/Kafka（默认 false，直连已启动实例；
#                                     为 true 时需通过环境/local.env 提供 PG_BIN_DIR/PG_DATA_DIR/PG_LOG_FILE/REDIS_BIN_DIR/KAFKA_HOME/KAFKA_CONFIG/CONSUL_BIN）
#   BENCH_STOP_ON_EXIT=true           结束后是否停止 5 微服务及本脚本拉起的中间件（默认 true）
#   BENCH_MEM_ABORT_MB=3072           宿主机 MemAvailable 强制中止线（MiB）
#   BENCH_ACTIVE_JSTACK=true          发压稳态期间是否后台主动抓取 jstack（默认 true）
#   BENCH_JSTACK_DELAY_SEC=...        主动 jstack 首次抓取延迟（秒；留空按 ramp 与峰值阶段自动计算）
#   BENCH_JSTACK_INTERVAL_SEC=15      主动 jstack 采样间隔（秒，默认 15）
#   BENCH_JSTACK_COUNT=3              主动 jstack 采样轮次（默认 3，输出 jstack-active-<svc>-<1..3>.txt）
#   BENCH_OUT_DIR=...                 自定义产物目录
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# 先加载可选本机覆盖，再应用 5w/10w 微服务高并发默认值（调用方环境变量始终优先生效）。
if [[ -f "${BENCH_LOCAL_ENV:-${SCRIPT_DIR}/local.env}" ]]; then
  # shellcheck disable=SC1090
  source "${BENCH_LOCAL_ENV:-${SCRIPT_DIR}/local.env}"
fi

export POSTOFFICE_JVM_OPTS="${POSTOFFICE_JVM_OPTS:--Xms1g -Xmx3g -XX:MaxDirectMemorySize=1536m}"
export POSTMASTER_JVM_OPTS="${POSTMASTER_JVM_OPTS:--Xms1g -Xmx2g}"
export POSTBOOK_JVM_OPTS="${POSTBOOK_JVM_OPTS:--Xms512m -Xmx1536m}"
export POSTMAN_JVM_OPTS="${POSTMAN_JVM_OPTS:--Xms384m -Xmx768m}"
export POSTDESK_JVM_OPTS="${POSTDESK_JVM_OPTS:--Xms384m -Xmx768m}"
export CHEESEIM_POSTOFFICE_MAX_CONNECTIONS="${CHEESEIM_POSTOFFICE_MAX_CONNECTIONS:-100000}"
export CHEESEIM_POSTOFFICE_AUTH_RATE_LIMIT_PER_SECOND="${CHEESEIM_POSTOFFICE_AUTH_RATE_LIMIT_PER_SECOND:-20000}"
export CHEESEIM_POSTOFFICE_AUTH_RATE_LIMIT_BURST="${CHEESEIM_POSTOFFICE_AUTH_RATE_LIMIT_BURST:-20000}"
export CHEESEIM_POSTOFFICE_BUSINESS_QUEUE_CAPACITY="${CHEESEIM_POSTOFFICE_BUSINESS_QUEUE_CAPACITY:-40000}"
export CHEESEIM_MICROSERVICES_POSTGRES_MAX_POOL_SIZE="${CHEESEIM_MICROSERVICES_POSTGRES_MAX_POOL_SIZE:-40}"
export CHEESEIM_MICROSERVICES_POSTGRES_MIN_IDLE="${CHEESEIM_MICROSERVICES_POSTGRES_MIN_IDLE:-10}"
export CHEESEIM_OBJECT_STORAGE_PROVIDER="${CHEESEIM_OBJECT_STORAGE_PROVIDER:-local}"
export KAFKA_TOPIC_PARTITIONS="${KAFKA_TOPIC_PARTITIONS:-12}"

# shellcheck source=common.env
source "${SCRIPT_DIR}/common.env"

STAGE="${1:-all}"
CASE_FILTER="${2:-}"
if [[ "${STAGE}" != "s0" && "${STAGE}" != "5w" && "${STAGE}" != "10w" && "${STAGE}" != "all" ]]; then
  echo "用法: $0 <s0|5w|10w|all> [case_filter]" >&2
  exit 2
fi

ulimit -n 262144 2>/dev/null || ulimit -n 131072 2>/dev/null || ulimit -n 65536 2>/dev/null || true

GIT_SHA="$(git -C "${REPO_ROOT}" rev-parse --short HEAD 2>/dev/null || echo unknown)"
GIT_DIRTY="$(git -C "${REPO_ROOT}" status --porcelain 2>/dev/null | wc -l | tr -d ' ')"
TS="$(date +%Y%m%d-%H%M%S)"
OUT_ROOT="${BENCH_OUT_DIR:-${SERVER_DIR}/perf/artifacts/microservices-${STAGE}-${GIT_SHA}-${TS}}"
mkdir -p "${OUT_ROOT}/tmp"
export TMPDIR="${OUT_ROOT}/tmp"

BENCH_AUTO_MW="${BENCH_AUTO_MW:-false}"
BENCH_STOP_ON_EXIT="${BENCH_STOP_ON_EXIT:-true}"
BENCH_MEM_ABORT_MB="${BENCH_MEM_ABORT_MB:-3072}"
BENCH_ACTIVE_JSTACK="${BENCH_ACTIVE_JSTACK:-true}"
BENCH_JSTACK_DELAY_SEC="${BENCH_JSTACK_DELAY_SEC:-}"
BENCH_JSTACK_INTERVAL_SEC="${BENCH_JSTACK_INTERVAL_SEC:-15}"
BENCH_JSTACK_COUNT="${BENCH_JSTACK_COUNT:-3}"
ACTIVE_SYS_SAMPLER_PID=""
ACTIVE_JSTACK_SAMPLER_PID=""
STARTED_PG="false"
STARTED_REDIS="false"
STARTED_CONSUL="false"
STARTED_KAFKA="false"
REDIS_PID=""
CONSUL_PID=""
KAFKA_PID=""

BENCH_DB_NAME="${BENCH_DB_NAME:-cheese_im_std_${STAGE}_${TS//-/_}}"
PG_HOST="${BENCH_PG_HOST:-127.0.0.1}"
PG_PORT="${BENCH_PG_PORT:-5432}"
CONSUL_HOST="${CONSUL_SERVER_ADDR%:*}"
CONSUL_PORT="${CONSUL_SERVER_ADDR##*:}"
KAFKA_HOST="${KAFKA_BOOTSTRAP_SERVERS%:*}"
KAFKA_PORT="${KAFKA_BOOTSTRAP_SERVERS##*:}"
TCP_ADDR="${TCP_ADDR:-127.0.0.1:5148}"
API_BASE="${CHEESEIM_API_BASE:-http://127.0.0.1:18079}"
POSTOFFICE_MGMT_PORT="${CHEESEIM_POSTOFFICE_MANAGEMENT_PORT:-19080}"
LOCAL_IPS_5W="${LOCAL_IPS_5W:-127.0.0.1,127.0.0.2,127.0.0.3,127.0.0.4}"
LOCAL_IPS_10W="${LOCAL_IPS_10W:-127.0.0.1,127.0.0.2,127.0.0.3,127.0.0.4,127.0.0.5,127.0.0.6,127.0.0.7,127.0.0.8}"

LOADGEN_BIN="${OUT_ROOT}/tcp-loadgen"
RESULTS_TSV="${OUT_ROOT}/results.tsv"
REPORT_MD="${OUT_ROOT}/report.md"

PG_BIN_DIR="${PG_BIN_DIR:-}"
PG_DATA_DIR="${PG_DATA_DIR:-}"
PG_LOG_FILE="${PG_LOG_FILE:-}"
REDIS_BIN_DIR="${REDIS_BIN_DIR:-}"
REDIS_LOG_FILE="${OUT_ROOT}/redis.log"
KAFKA_HOME="${KAFKA_HOME:-}"
KAFKA_CONFIG="${KAFKA_CONFIG:-}"
KAFKA_HEAP_OPTS="${KAFKA_HEAP_OPTS:--Xms512m -Xmx1g}"
KAFKA_LOG_FILE="${OUT_ROOT}/kafka.log"
CONSUL_BIN="${CONSUL_BIN:-}"
CONSUL_LOG_FILE="${OUT_ROOT}/consul.log"

SVC_MGMT_SPECS=(
  "postdesk:19079"
  "postoffice:19080"
  "postmaster:19081"
  "postman:19082"
  "postbook:19085"
)

export CHEESEIM_STORAGE_TYPE="postgres"
export CHEESEIM_BUSINESS_STORAGE_TYPE="postgres"
export CHEESEIM_HISTORY_STORAGE_TYPE="postgres"
export CHEESEIM_POSTGRES_URL="jdbc:postgresql://${PG_HOST}:${PG_PORT}/${BENCH_DB_NAME}"
export CHEESEIM_API_BASE="${API_BASE}"

port_open() {
  timeout 1 bash -c "exec 3<>/dev/tcp/$1/$2" 2>/dev/null
}

resolve_kafka_bin() {
  local tool="$1"
  if [[ -n "${KAFKA_HOME}" && -x "${KAFKA_HOME}/bin/${tool}" ]]; then
    echo "${KAFKA_HOME}/bin/${tool}"
    return 0
  fi
  if command -v "${tool}" >/dev/null 2>&1; then
    command -v "${tool}"
    return 0
  fi
  return 1
}

init_bench_db_via_jdbc() {
  local java_bin pg_jdbc_jar java_src
  java_bin="$(resolve_java25)"
  pg_jdbc_jar="$(find "${HOME}/.gradle/caches" -name "postgresql-*.jar" ! -name "*-sources.jar" ! -name "*-javadoc.jar" 2>/dev/null | sort -V | tail -n 1 || true)"
  if [[ -z "${pg_jdbc_jar}" ]]; then
    echo "[error] 缺少 psql 且未在 ~/.gradle/caches 找到 postgresql JDBC jar" >&2
    exit 1
  fi
  java_src="$(mktemp "${TMPDIR}/InitBenchDb-XXXXXX.java")"
  cat > "${java_src}" <<'JAVA'
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

public class InitBenchDb {
    public static void main(String[] args) throws Exception {
        String baseUrl = args[0];
        String dbName = args[1];
        String user = args[2];
        String pass = args[3];
        DriverManager.setLoginTimeout(10);
        try (Connection c = DriverManager.getConnection(baseUrl + "/postgres", user, pass);
             Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + dbName + " WITH (FORCE)");
            st.execute("CREATE DATABASE " + dbName);
        }
        try (Connection c = DriverManager.getConnection(baseUrl + "/" + dbName, user, pass);
             Statement st = c.createStatement()) {
            for (int i = 4; i < args.length; i++) {
                String sql = Files.readString(Path.of(args[i]), StandardCharsets.UTF_8);
                st.execute(sql);
            }
            st.execute("ANALYZE");
        }
    }
}
JAVA
  "${java_bin}" -cp "${pg_jdbc_jar}" "${java_src}" \
    "jdbc:postgresql://${PG_HOST}:${PG_PORT}" \
    "${BENCH_DB_NAME}" \
    "${CHEESEIM_POSTGRES_USERNAME}" \
    "${CHEESEIM_POSTGRES_PASSWORD}" \
    "${REPO_ROOT}/distro/postgres/schema-business.sql" \
    "${REPO_ROOT}/distro/postgres/schema-history.sql"
  rm -f "${java_src}"
}

reset_kafka_topics() {
  local topics_bin groups_bin
  topics_bin="$(resolve_kafka_bin "kafka-topics.sh")" || {
    echo "[error] 未找到 kafka-topics.sh（请设置 KAFKA_HOME 或加入 PATH）" >&2
    exit 1
  }
  groups_bin="$(resolve_kafka_bin "kafka-consumer-groups.sh" || true)"

  echo "=== 清理并重建 Kafka IM 主题 (partitions=${KAFKA_TOPIC_PARTITIONS}) ==="
  # 清理历史遗留消费组，确保新库从干净偏移起步
  if [[ -n "${groups_bin}" ]]; then
    local existing_groups g
    existing_groups="$("${groups_bin}" --bootstrap-server "${KAFKA_BOOTSTRAP_SERVERS}" --list 2>/dev/null || true)"
    while IFS= read -r g; do
      [[ -z "${g}" ]] && continue
      "${groups_bin}" --bootstrap-server "${KAFKA_BOOTSTRAP_SERVERS}" --delete --group "${g}" >/dev/null 2>&1 || true
    done <<< "${existing_groups}"
  fi

  local existing_topics t
  existing_topics="$("${topics_bin}" --bootstrap-server "${KAFKA_BOOTSTRAP_SERVERS}" --list 2>/dev/null || true)"
  local purge_list=("ingress" "ingress.DLT" "group-fanout" "group-fanout.DLT" "offlinepush" "offlinepush.DLT" "delivery" "delivery.DLT")
  local deleted_any="false"
  for t in "${purge_list[@]}"; do
    if grep -Fxq "${t}" <<< "${existing_topics}"; then
      echo "  删除旧主题: ${t}"
      "${topics_bin}" --bootstrap-server "${KAFKA_BOOTSTRAP_SERVERS}" --delete --topic "${t}" >/dev/null 2>&1 || true
      deleted_any="true"
    fi
  done

  if [[ "${deleted_any}" == "true" ]]; then
    local waited=0
    while (( waited < 30 )); do
      local cur
      cur="$("${topics_bin}" --bootstrap-server "${KAFKA_BOOTSTRAP_SERVERS}" --list 2>/dev/null || true)"
      local still_present="false"
      for t in "${purge_list[@]}"; do
        if grep -Fxq "${t}" <<< "${cur}"; then
          still_present="true"
          break
        fi
      done
      if [[ "${still_present}" == "false" ]]; then
        break
      fi
      sleep 1
      waited=$((waited + 1))
    done
  fi

  local create_args=(
    --bootstrap-server "${KAFKA_BOOTSTRAP_SERVERS}"
    --partitions "${KAFKA_TOPIC_PARTITIONS}"
    --replication-factor 1
    --min-in-sync-replicas 1
  )
  if [[ -n "${KAFKA_HOME}" ]]; then
    create_args+=(--kafka-home "${KAFKA_HOME}")
  fi
  bash "${REPO_ROOT}/distro/create-im-topics.sh" "${create_args[@]}"
}

ensure_middleware() {
  # 1) PostgreSQL
  if ! port_open "${PG_HOST}" "${PG_PORT}"; then
    if [[ "${BENCH_AUTO_MW}" != "true" ]]; then
      echo "[error] PostgreSQL ${PG_HOST}:${PG_PORT} 未启动（如需自动拉起，请设置 BENCH_AUTO_MW=true 及 PG_BIN_DIR/PG_DATA_DIR/PG_LOG_FILE）" >&2
      exit 1
    fi
    if [[ -z "${PG_BIN_DIR}" || -z "${PG_DATA_DIR}" || -z "${PG_LOG_FILE}" ]]; then
      echo "[error] BENCH_AUTO_MW=true 但缺少必需变量：PG_BIN_DIR、PG_DATA_DIR、PG_LOG_FILE" >&2
      exit 1
    fi
    if [[ ! -x "${PG_BIN_DIR}/pg_ctl" ]]; then
      echo "[error] 未找到可执行文件：${PG_BIN_DIR}/pg_ctl" >&2
      exit 1
    fi
    if [[ -f "${PG_DATA_DIR}/postmaster.pid" ]]; then
      local stale_pid
      stale_pid="$(head -n 1 "${PG_DATA_DIR}/postmaster.pid" 2>/dev/null || true)"
      if [[ -z "${stale_pid}" ]] || ! kill -0 "${stale_pid}" 2>/dev/null; then
        echo "[warn] 清理残留 PG postmaster.pid (stale pid=${stale_pid})"
        rm -f "${PG_DATA_DIR}/postmaster.pid"
      fi
    fi
    echo "=== 启动 PostgreSQL (${PG_DATA_DIR}) ==="
    "${PG_BIN_DIR}/pg_ctl" -D "${PG_DATA_DIR}" -l "${PG_LOG_FILE}" start
    STARTED_PG="true"
    for _ in $(seq 1 30); do
      port_open "${PG_HOST}" "${PG_PORT}" && break
      sleep 1
    done
  fi
  port_open "${PG_HOST}" "${PG_PORT}" || { echo "[error] PostgreSQL 启动超时" >&2; exit 1; }

  # 2) Redis
  if ! port_open "${SPRING_DATA_REDIS_HOST}" "${SPRING_DATA_REDIS_PORT}"; then
    if [[ "${BENCH_AUTO_MW}" != "true" ]]; then
      echo "[error] Redis ${SPRING_DATA_REDIS_HOST}:${SPRING_DATA_REDIS_PORT} 未启动（如需自动拉起，请设置 BENCH_AUTO_MW=true 及 REDIS_BIN_DIR）" >&2
      exit 1
    fi
    if [[ -z "${REDIS_BIN_DIR}" || ! -x "${REDIS_BIN_DIR}/redis-server" ]]; then
      echo "[error] BENCH_AUTO_MW=true 但缺少可执行文件：REDIS_BIN_DIR/redis-server (REDIS_BIN_DIR='${REDIS_BIN_DIR}')" >&2
      exit 1
    fi
    echo "=== 启动 Redis (${REDIS_BIN_DIR}/redis-server) ==="
    setsid "${REDIS_BIN_DIR}/redis-server" \
      --bind 127.0.0.1 \
      --port "${SPRING_DATA_REDIS_PORT}" \
      --save "" \
      --appendonly no \
      --maxmemory 4gb \
      --maxmemory-policy noeviction \
      --daemonize no \
      </dev/null > "${REDIS_LOG_FILE}" 2>&1 &
    REDIS_PID=$!
    STARTED_REDIS="true"
    for _ in $(seq 1 20); do
      port_open "${SPRING_DATA_REDIS_HOST}" "${SPRING_DATA_REDIS_PORT}" && break
      sleep 0.5
    done
  fi
  port_open "${SPRING_DATA_REDIS_HOST}" "${SPRING_DATA_REDIS_PORT}" || { echo "[error] Redis 启动超时" >&2; exit 1; }

  # 3) Consul
  if ! port_open "${CONSUL_HOST}" "${CONSUL_PORT}"; then
    if [[ "${BENCH_AUTO_MW}" != "true" ]]; then
      echo "[error] Consul ${CONSUL_HOST}:${CONSUL_PORT} 未启动（如需自动拉起，请设置 BENCH_AUTO_MW=true 及 CONSUL_BIN）" >&2
      exit 1
    fi
    if [[ -z "${CONSUL_BIN}" || ! -x "${CONSUL_BIN}" ]]; then
      echo "[error] BENCH_AUTO_MW=true 但缺少可执行文件：CONSUL_BIN='${CONSUL_BIN}'" >&2
      exit 1
    fi
    echo "=== 启动 Consul dev agent (${CONSUL_BIN}) ==="
    setsid "${CONSUL_BIN}" agent -dev -bind=127.0.0.1 -client=127.0.0.1 \
      -hcl='limits { http_max_conns_per_client = 4000 }' \
      </dev/null > "${CONSUL_LOG_FILE}" 2>&1 &
    CONSUL_PID=$!
    STARTED_CONSUL="true"
    for _ in $(seq 1 30); do
      if curl -fsS --max-time 2 "http://${CONSUL_HOST}:${CONSUL_PORT}/v1/status/leader" 2>/dev/null | grep -q '127.0.0.1'; then
        break
      fi
      sleep 1
    done
  fi
  port_open "${CONSUL_HOST}" "${CONSUL_PORT}" || { echo "[error] Consul 启动超时" >&2; exit 1; }

  # 4) Kafka KRaft
  if ! port_open "${KAFKA_HOST}" "${KAFKA_PORT}"; then
    if [[ "${BENCH_AUTO_MW}" != "true" ]]; then
      echo "[error] Kafka ${KAFKA_HOST}:${KAFKA_PORT} 未启动（如需自动拉起，请设置 BENCH_AUTO_MW=true 及 KAFKA_HOME/KAFKA_CONFIG）" >&2
      exit 1
    fi
    if [[ -z "${KAFKA_HOME}" || ! -x "${KAFKA_HOME}/bin/kafka-server-start.sh" || -z "${KAFKA_CONFIG}" || ! -f "${KAFKA_CONFIG}" ]]; then
      echo "[error] BENCH_AUTO_MW=true 但缺少有效 KAFKA_HOME='${KAFKA_HOME}' 或 KAFKA_CONFIG='${KAFKA_CONFIG}'" >&2
      exit 1
    fi
    echo "=== 启动 Kafka KRaft (${KAFKA_HOME}, heap='${KAFKA_HEAP_OPTS}') ==="
    setsid env KAFKA_HEAP_OPTS="${KAFKA_HEAP_OPTS}" \
      "${KAFKA_HOME}/bin/kafka-server-start.sh" "${KAFKA_CONFIG}" \
      </dev/null > "${KAFKA_LOG_FILE}" 2>&1 &
    KAFKA_PID=$!
    STARTED_KAFKA="true"
    local topics_bin
    topics_bin="$(resolve_kafka_bin "kafka-topics.sh")"
    for _ in $(seq 1 45); do
      if port_open "${KAFKA_HOST}" "${KAFKA_PORT}" && "${topics_bin}" --bootstrap-server "${KAFKA_BOOTSTRAP_SERVERS}" --list >/dev/null 2>&1; then
        break
      fi
      sleep 1
    done
  fi
  port_open "${KAFKA_HOST}" "${KAFKA_PORT}" || { echo "[error] Kafka 启动超时" >&2; exit 1; }

  # 先停止可能残留的微服务，避免占住旧库/旧 Kafka 消费组
  bash "${SCRIPT_DIR}/03-start-microservices.sh" stop || true

  # 重置 Kafka 主题与消费组
  reset_kafka_topics

  # 初始化隔离 PG 数据库
  echo "=== 初始化隔离 PostgreSQL 数据库: ${BENCH_DB_NAME} ==="
  local psql_cmd="${PSQL_BIN:-$(command -v psql || true)}"
  if [[ -n "${psql_cmd}" && -x "${psql_cmd}" ]]; then
    PGPASSWORD="${CHEESEIM_POSTGRES_PASSWORD}" "${psql_cmd}" -X -w -U "${CHEESEIM_POSTGRES_USERNAME}" -h "${PG_HOST}" -p "${PG_PORT}" -d postgres -v ON_ERROR_STOP=1 \
      -c "DROP DATABASE IF EXISTS ${BENCH_DB_NAME} WITH (FORCE);" \
      -c "CREATE DATABASE ${BENCH_DB_NAME};"
    PGPASSWORD="${CHEESEIM_POSTGRES_PASSWORD}" "${psql_cmd}" -X -w -U "${CHEESEIM_POSTGRES_USERNAME}" -h "${PG_HOST}" -p "${PG_PORT}" -d "${BENCH_DB_NAME}" -v ON_ERROR_STOP=1 \
      -f "${REPO_ROOT}/distro/postgres/schema-business.sql" \
      -f "${REPO_ROOT}/distro/postgres/schema-history.sql" \
      -c "ANALYZE;" >/dev/null
  else
    init_bench_db_via_jdbc
  fi

  echo "=== 清空 Redis 隔离库 ==="
  redis-cli -h "${SPRING_DATA_REDIS_HOST}" -p "${SPRING_DATA_REDIS_PORT}" FLUSHDB >/dev/null
  redis-cli -h "${SPRING_DATA_REDIS_HOST}" -p "${SPRING_DATA_REDIS_PORT}" CONFIG RESETSTAT >/dev/null
}

build_artifacts() {
  echo "=== 构建 Go tcp-loadgen ==="
  (cd "${LOADGEN_DIR}" && go test -count=1 ./... && go build -o "${LOADGEN_BIN}" .)

  local need_build="${BENCH_REBUILD_JAR:-false}"
  local mod
  for mod in services/postbook services/postmaster services/postman services/postoffice services/postdesk; do
    if ! find_boot_jar "${mod}" >/dev/null 2>&1; then
      need_build="true"
      break
    fi
  done
  if [[ "${need_build}" == "true" ]]; then
    echo "=== 构建 5 个微服务 bootJar ==="
    local java_bin java_home
    java_bin="$(resolve_java25)"
    java_home="$(cd "$(dirname "${java_bin}")/.." && pwd)"
    (cd "${SERVER_DIR}" && JAVA_HOME="${java_home}" ./gradlew :postbook:bootJar :postmaster:bootJar :postman:bootJar :postoffice:bootJar :postdesk:bootJar)
  fi
}

restart_microservices() {
  echo "=== 启动 5 独立微服务 (DB=${BENCH_DB_NAME}, maxConns=${CHEESEIM_POSTOFFICE_MAX_CONNECTIONS}, pgPool=${CHEESEIM_MICROSERVICES_POSTGRES_MAX_POOL_SIZE}) ==="
  bash "${SCRIPT_DIR}/03-start-microservices.sh" stop || true
  redis-cli -h "${SPRING_DATA_REDIS_HOST}" -p "${SPRING_DATA_REDIS_PORT}" FLUSHDB >/dev/null
  redis-cli -h "${SPRING_DATA_REDIS_HOST}" -p "${SPRING_DATA_REDIS_PORT}" CONFIG RESETSTAT >/dev/null
  bash "${SCRIPT_DIR}/03-start-microservices.sh" start
  bash "${SCRIPT_DIR}/03-start-microservices.sh" status
}

get_jcmd_bin() {
  local java_bin
  java_bin="$(resolve_java25)"
  echo "$(dirname "${java_bin}")/jcmd"
}

capture_jstack() {
  local out_dir="$1"
  local jcmd_bin
  jcmd_bin="$(get_jcmd_bin)"
  local svc pid_file pid rounds i
  for svc in postoffice postmaster postbook postman postdesk; do
    pid_file="${RUNTIME_DIR}/microservices/${svc}.pid"
    [[ -f "${pid_file}" ]] || continue
    pid="$(cat "${pid_file}")"
    kill -0 "${pid}" 2>/dev/null || continue
    rounds=2
    if [[ "${svc}" == "postoffice" || "${svc}" == "postmaster" ]]; then
      rounds=5
    fi
    for i in $(seq 1 "${rounds}"); do
      "${jcmd_bin}" "${pid}" Thread.print > "${out_dir}/jstack-${svc}-${i}.txt" 2>&1 || true
      sleep 1
    done
  done
}

parse_duration_sec() {
  local spec="${1:-0}"
  python3 - "${spec}" <<'PY'
import re, sys
s = (sys.argv[1] or "").strip()
if not s:
    print(0)
    sys.exit(0)
if s.isdigit():
    print(int(s))
    sys.exit(0)
total = 0.0
for val, unit in re.findall(r"(\d+(?:\.\d+)?)\s*([hms])", s.lower()):
    v = float(val)
    if unit == "h":
        total += v * 3600
    elif unit == "m":
        total += v * 60
    elif unit == "s":
        total += v
print(int(round(total)))
PY
}

compute_midrun_jstack_delay() {
  local ramp_spec="${1:-0s}"
  local load_kind="${2:-hold}"
  local load_spec="${3:-30s}"
  if [[ -n "${BENCH_JSTACK_DELAY_SEC}" ]]; then
    echo "${BENCH_JSTACK_DELAY_SEC}"
    return 0
  fi
  local ramp_sec
  ramp_sec="$(parse_duration_sec "${ramp_spec}")"
  if [[ "${load_kind}" == "stages" ]]; then
    python3 - "${ramp_sec}" "${load_spec}" <<'PY'
import re, sys

ramp_sec = int(sys.argv[1])
stages_spec = sys.argv[2]

def parse_dur(s):
    s = (s or "").strip()
    if s.isdigit():
        return int(s)
    total = 0.0
    for val, unit in re.findall(r"(\d+(?:\.\d+)?)\s*([hms])", s.lower()):
        v = float(val)
        total += v * (3600 if unit == "h" else 60 if unit == "m" else 1)
    return int(round(total))

offset = 0
peak_rate = -1
peak_offset = 0
peak_dur = 30
for item in stages_spec.split(","):
    item = item.strip()
    if not item or ":" not in item:
        continue
    rate_s, dur_s = item.split(":", 1)
    try:
        rate = float(rate_s)
    except ValueError:
        rate = 0.0
    dur = max(1, parse_dur(dur_s))
    if rate > peak_rate:
        peak_rate = rate
        peak_offset = offset
        peak_dur = dur
    offset += dur

in_stage = min(20, max(3, peak_dur // 4))
print(ramp_sec + peak_offset + in_stage)
PY
  else
    local hold_sec
    hold_sec="$(parse_duration_sec "${load_spec}")"
    local in_hold=$(( hold_sec / 4 ))
    if (( in_hold > 20 )); then
      in_hold=20
    elif (( in_hold < 3 )); then
      in_hold=3
    fi
    if (( hold_sec > 0 && in_hold >= hold_sec )); then
      in_hold=$(( hold_sec > 1 ? hold_sec / 2 : 1 ))
    fi
    echo $(( ramp_sec + in_hold ))
  fi
}

extract_loadgen_jstack_delay() {
  local ramp_spec="0s"
  local hold_spec=""
  local stages_spec=""
  while (( $# > 0 )); do
    case "$1" in
      --ramp)
        ramp_spec="${2:-0s}"
        shift 2
        ;;
      --ramp=*)
        ramp_spec="${1#--ramp=}"
        shift
        ;;
      --hold)
        hold_spec="${2:-}"
        shift 2
        ;;
      --hold=*)
        hold_spec="${1#--hold=}"
        shift
        ;;
      --rate-stages)
        stages_spec="${2:-}"
        shift 2
        ;;
      --rate-stages=*)
        stages_spec="${1#--rate-stages=}"
        shift
        ;;
      *)
        shift
        ;;
    esac
  done
  if [[ -n "${stages_spec}" ]]; then
    compute_midrun_jstack_delay "${ramp_spec}" "stages" "${stages_spec}"
  else
    compute_midrun_jstack_delay "${ramp_spec}" "hold" "${hold_spec:-30s}"
  fi
}

start_midrun_jstack_sampler() {
  local out_dir="$1"
  local delay_sec="$2"
  local interval_sec="${BENCH_JSTACK_INTERVAL_SEC:-15}"
  local count="${BENCH_JSTACK_COUNT:-3}"
  local jcmd_bin
  jcmd_bin="$(get_jcmd_bin)"
  (
    child_pid=""
    stop_now="false"
    on_term() {
      stop_now="true"
      if [[ -n "${child_pid}" ]]; then
        kill -TERM "${child_pid}" 2>/dev/null || true
      fi
      exit 0
    }
    trap on_term TERM INT

    interruptible_sleep() {
      local sec="$1"
      (( sec <= 0 )) && return 0
      sleep "${sec}" &
      child_pid=$!
      wait "${child_pid}" 2>/dev/null || true
      child_pid=""
    }

    interruptible_sleep "${delay_sec}"
    [[ "${stop_now}" == "true" ]] && exit 0

    local round svc pid_file pid out_file
    for round in $(seq 1 "${count}"); do
      [[ "${stop_now}" == "true" ]] && exit 0
      for svc in postoffice postbook postmaster; do
        [[ "${stop_now}" == "true" ]] && exit 0
        pid_file="${RUNTIME_DIR}/microservices/${svc}.pid"
        [[ -f "${pid_file}" ]] || continue
        pid="$(cat "${pid_file}" 2>/dev/null || true)"
        [[ -n "${pid}" ]] && kill -0 "${pid}" 2>/dev/null || continue
        out_file="${out_dir}/jstack-active-${svc}-${round}.txt"
        {
          echo "# captured_at=$(date -Iseconds) service=${svc} pid=${pid} round=${round}/${count}"
        } > "${out_file}"
        timeout 10 "${jcmd_bin}" "${pid}" Thread.print >> "${out_file}" 2>&1 &
        child_pid=$!
        wait "${child_pid}" 2>/dev/null || true
        child_pid=""
      done
      if (( round < count )); then
        interruptible_sleep "${interval_sec}"
      fi
    done
  ) </dev/null >/dev/null 2>&1 &
  ACTIVE_JSTACK_SAMPLER_PID=$!
}

stop_midrun_jstack_sampler() {
  local sampler_pid="${1:-}"
  [[ -n "${sampler_pid}" ]] || return 0
  if kill -0 "${sampler_pid}" 2>/dev/null; then
    kill -TERM "${sampler_pid}" 2>/dev/null || true
    local i
    for i in $(seq 1 10); do
      kill -0 "${sampler_pid}" 2>/dev/null || break
      sleep 0.2
    done
    if kill -0 "${sampler_pid}" 2>/dev/null; then
      pkill -TERM -P "${sampler_pid}" 2>/dev/null || true
      kill -KILL "${sampler_pid}" 2>/dev/null || true
    fi
  fi
  wait "${sampler_pid}" 2>/dev/null || true
}

summarize_active_jstack() {
  local out_dir="$1"
  python3 - "${out_dir}" <<'PY'
import glob, os, re, sys

out_dir = sys.argv[1]
files = sorted(glob.glob(os.path.join(out_dir, "jstack-active-*.txt")))
if not files:
    sys.exit(0)

by_svc = {}
state_re = re.compile(r"^\s*java\.lang\.Thread\.State:\s+(\S+)")
for path in files:
    base = os.path.basename(path)
    m = re.match(r"jstack-active-([^-]+)-(\d+)\.txt$", base)
    if not m:
        continue
    svc, rnd = m.group(1), int(m.group(2))
    counts = {"RUNNABLE": 0, "WAITING": 0, "TIMED_WAITING": 0, "BLOCKED": 0}
    ts = ""
    with open(path, encoding="utf-8", errors="ignore") as f:
        for line in f:
            if line.startswith("# captured_at="):
                ts = line.split()[1].split("=", 1)[1] if len(line.split()) > 1 else ""
            ms = state_re.match(line)
            if ms:
                st = ms.group(1)
                if st in counts:
                    counts[st] += 1
    by_svc.setdefault(svc, []).append((rnd, ts, counts))

lines = []
for svc in ("postoffice", "postbook", "postmaster"):
    if svc not in by_svc:
        continue
    parts = []
    for rnd, ts, c in sorted(by_svc[svc]):
        parts.append(f"#{rnd}(R={c['RUNNABLE']},W={c['WAITING']},TW={c['TIMED_WAITING']},B={c['BLOCKED']})")
    lines.append(f"[jstack-active] {svc}: " + " ".join(parts))

if lines:
    with open(os.path.join(out_dir, "jstack-active-summary.txt"), "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    for l in lines:
        print(l)
PY
}

snapshot_redis() {
  local out_file="$1"
  {
    echo "# DBSIZE"
    redis-cli -h "${SPRING_DATA_REDIS_HOST}" -p "${SPRING_DATA_REDIS_PORT}" DBSIZE 2>/dev/null || true
    echo "# INFO stats"
    redis-cli -h "${SPRING_DATA_REDIS_HOST}" -p "${SPRING_DATA_REDIS_PORT}" INFO stats 2>/dev/null || true
    echo "# INFO memory"
    redis-cli -h "${SPRING_DATA_REDIS_HOST}" -p "${SPRING_DATA_REDIS_PORT}" INFO memory 2>/dev/null || true
    echo "# INFO commandstats"
    redis-cli -h "${SPRING_DATA_REDIS_HOST}" -p "${SPRING_DATA_REDIS_PORT}" INFO commandstats 2>/dev/null || true
  } > "${out_file}"
}

snapshot_prom() {
  local out_dir="$1"
  local phase="$2"
  local spec svc port
  for spec in "${SVC_MGMT_SPECS[@]}"; do
    svc="${spec%:*}"
    port="${spec##*:}"
    curl -fsS --max-time 5 "http://127.0.0.1:${port}/actuator/prometheus" \
      > "${out_dir}/prom-${phase}-${svc}.txt" 2>/dev/null || true
  done
}

snapshot_kafka_lag() {
  local out_file="$1"
  local groups_bin
  groups_bin="$(resolve_kafka_bin "kafka-consumer-groups.sh" || true)"
  [[ -n "${groups_bin}" ]] || return 0
  timeout 15 "${groups_bin}" --bootstrap-server "${KAFKA_BOOTSTRAP_SERVERS}" --all-groups --describe \
    > "${out_file}" 2>&1 || true
}

wait_cleanup_drain() {
  # 轮询 postoffice (:19080) 的活跃连接数与断连批清理队列深度，严禁 awk exit 触发 SIGPIPE。
  local max_wait="${BENCH_CLEANUP_WAIT_SEC:-25}"
  local started_ms
  started_ms="$(date +%s%3N)"
  local waited=0
  local active="0"
  local cleanup_depth="0"
  while (( waited < max_wait )); do
    local prom
    prom="$(curl -fsS --max-time 2 "http://127.0.0.1:${POSTOFFICE_MGMT_PORT}/actuator/prometheus" 2>/dev/null || true)"
    read -r active cleanup_depth < <(
      awk '
        !a_found && /^cheeseim_gateway_connections(\{[^}]*state="total"[^}]*\}|_active\{)/ { a = int($NF); a_found = 1 }
        !c_found && /^cheeseim_postoffice_cleanup_queue_depth(\{| )/ { c = int($NF); c_found = 1 }
        END { printf "%d %d\n", a + 0, c + 0 }
      ' <<< "${prom}"
    )
    active="${active:-0}"
    cleanup_depth="${cleanup_depth:-0}"
    if [[ "${active}" == "0" && "${cleanup_depth}" == "0" ]]; then
      break
    fi
    sleep 1
    waited=$((waited + 1))
  done
  if (( waited > 0 )); then
    sleep 1
  fi
  local elapsed_ms=$(( $(date +%s%3N) - started_ms ))
  echo "[cleanup] postoffice(:${POSTOFFICE_MGMT_PORT}) drain finished in ${elapsed_ms}ms (waited=${waited}s, active=${active}, cleanup_queue_depth=${cleanup_depth})"
}

mem_available_mb() {
  awk '/^MemAvailable:/ {printf "%d", $2/1024}' /proc/meminfo
}

start_sampler() {
  local out_file="$1"
  local abort_flag="$2"
  local guard_enabled="${3:-false}"
  local target_pids_file="${4:-}"
  (
    local breach_streak=0
    while true; do
      local avail_mb
      avail_mb="$(mem_available_mb)"
      {
        echo "--- $(date -Iseconds) MemAvailable=${avail_mb}MiB ---"
        ss -s 2>/dev/null | head -n 5 || true
        grep -E '^TCP:' /proc/net/sockstat 2>/dev/null || true
        free -m | head -n 3
        # 按 5 个微服务 PID 逐项记录 RSS 并汇总
        local svc_rss_sum_kb=0
        local svc_line=""
        local svc pid_file pid rss_kb
        for svc in postoffice postmaster postbook postman postdesk; do
          pid_file="${RUNTIME_DIR}/microservices/${svc}.pid"
          if [[ -f "${pid_file}" ]]; then
            pid="$(cat "${pid_file}" 2>/dev/null || true)"
            if [[ -n "${pid}" ]] && kill -0 "${pid}" 2>/dev/null; then
              rss_kb="$(ps -p "${pid}" -o rss= 2>/dev/null | tr -d ' ' || echo 0)"
              rss_kb="${rss_kb:-0}"
              svc_rss_sum_kb=$((svc_rss_sum_kb + rss_kb))
              svc_line="${svc_line} ${svc}=$((rss_kb / 1024))MiB"
            fi
          fi
        done
        local kafka_rss_kb=0 consul_rss_kb=0 redis_rss_kb=0 pg_rss_kb=0 loadgen_rss_kb=0
        if [[ -n "${KAFKA_PID}" ]] && kill -0 "${KAFKA_PID}" 2>/dev/null; then
          kafka_rss_kb="$(ps -p "${KAFKA_PID}" -o rss= 2>/dev/null | tr -d ' ' || echo 0)"
        else
          kafka_rss_kb="$(ps -eo rss,args 2>/dev/null | awk '/kafka\.Kafka/ && !/awk/ {s+=$1} END{print s+0}')"
        fi
        consul_rss_kb="$(ps -eo rss,comm 2>/dev/null | awk '$2=="consul" {s+=$1} END{print s+0}')"
        redis_rss_kb="$(ps -eo rss,comm 2>/dev/null | awk '$2=="redis-server" {s+=$1} END{print s+0}')"
        pg_rss_kb="$(ps -eo rss,comm 2>/dev/null | awk '$2=="postgres" {s+=$1} END{print s+0}')"
        loadgen_rss_kb="$(ps -eo rss,comm 2>/dev/null | awk '$2=="tcp-loadgen" {s+=$1} END{print s+0}')"
        echo "RSS_SUMMARY: 5svc_total=$((svc_rss_sum_kb / 1024))MiB (${svc_line# }) | kafka=$((kafka_rss_kb / 1024))MiB consul=$((consul_rss_kb / 1024))MiB redis=$((redis_rss_kb / 1024))MiB pg=$((pg_rss_kb / 1024))MiB loadgen=$((loadgen_rss_kb / 1024))MiB"
        ps -eo pid,pcpu,pmem,rss,vsz,nlwp,comm --sort=-rss | grep -E 'PID|java|postgres|redis-server|consul|tcp-loadgen' | head -n 16 || true
      } >> "${out_file}"
      if [[ "${guard_enabled}" == "true" && "${avail_mb}" -lt "${BENCH_MEM_ABORT_MB}" ]]; then
        breach_streak=$((breach_streak + 1))
        echo "GUARD_BREACH: MemAvailable=${avail_mb}MiB < ${BENCH_MEM_ABORT_MB}MiB (streak=${breach_streak})" >> "${abort_flag}"
        if (( breach_streak >= 2 )) && [[ -n "${target_pids_file}" && -s "${target_pids_file}" ]]; then
          local tpid
          while IFS= read -r tpid; do
            [[ -n "${tpid}" ]] && kill -TERM "${tpid}" 2>/dev/null || true
          done < "${target_pids_file}"
        fi
      else
        breach_streak=0
      fi
      sleep 5
    done
  ) </dev/null >/dev/null 2>&1 &
  echo $!
}

should_run() {
  local case_id="$1"
  [[ -z "${CASE_FILTER}" || ",${CASE_FILTER}," == *",${case_id},"* ]]
}

record_single_case() {
  local case_id="$1"
  local out_dir="$2"
  local exit_code="$3"
  local audit_status="$4"
  local note="$5"
  python3 - "${case_id}" "${out_dir}" "${exit_code}" "${audit_status}" "${note}" "${RESULTS_TSV}" <<'PY'
import json, os, re, sys

case_id, out_dir, exit_code, audit_status, note, tsv_path = sys.argv[1:7]

def parse_redis(path):
    res = {"total_commands": 0, "evicted": 0, "mem_mb": 0.0, "dbsize": 0, "cmds": {}}
    if not os.path.exists(path):
        return res
    sec = ""
    with open(path, encoding="utf-8", errors="ignore") as f:
        for line in f:
            line = line.strip()
            if line.startswith("# "):
                sec = line[2:]
                continue
            if sec == "DBSIZE" and line.isdigit():
                res["dbsize"] = int(line)
            elif line.startswith("total_commands_processed:"):
                res["total_commands"] = int(line.split(":", 1)[1])
            elif line.startswith("evicted_keys:"):
                res["evicted"] = int(line.split(":", 1)[1])
            elif line.startswith("used_memory:"):
                res["mem_mb"] = int(line.split(":", 1)[1]) / (1024 * 1024)
            elif line.startswith("cmdstat_"):
                m = re.match(r"cmdstat_([^:]+):calls=(\d+)", line)
                if m:
                    res["cmds"][m.group(1)] = int(m.group(2))
    return res

def parse_prom_samples(path):
    samples = {}
    if not os.path.exists(path):
        return samples
    with open(path, encoding="utf-8", errors="ignore") as f:
        for line in f:
            if not line or line.startswith("#") or "_bucket{" in line:
                continue
            parts = line.strip().split()
            if len(parts) < 2:
                continue
            series = parts[0]
            try:
                samples[series] = float(parts[-1])
            except ValueError:
                pass
    return samples

prom_cache = {}
def load_prom_pair(svc):
    if svc not in prom_cache:
        before = parse_prom_samples(os.path.join(out_dir, f"prom-before-{svc}.txt"))
        after = parse_prom_samples(os.path.join(out_dir, f"prom-after-{svc}.txt"))
        prom_cache[svc] = (before, after)
    return prom_cache[svc]

def series_metric_name(series):
    idx = series.find("{")
    return series[:idx] if idx != -1 else series

def prom_delta(svc, metric_name, required_substrings=()):
    """Strictly compute sum(max(0, after[series] - before[series])) per series."""
    before, after = load_prom_pair(svc)
    total = 0.0
    for series, val_after in after.items():
        if series_metric_name(series) != metric_name:
            continue
        if all(sub in series for sub in required_substrings):
            val_before = before.get(series, 0.0)
            total += max(0.0, val_after - val_before)
    return total

def prom_avg_ms(svc, base_metric_name, required_substrings=()):
    """Strictly compute (delta_sum / delta_count) * 1000.0 from (prom_after - prom_before)."""
    d_sum = prom_delta(svc, f"{base_metric_name}_sum", required_substrings)
    d_cnt = prom_delta(svc, f"{base_metric_name}_count", required_substrings)
    if d_cnt <= 0.0:
        return None, 0
    return (d_sum / d_cnt) * 1000.0, int(round(d_cnt))

rb = parse_redis(os.path.join(out_dir, "redis-before.txt"))
ra = parse_redis(os.path.join(out_dir, "redis-after.txt"))
d_total = max(0, ra["total_commands"] - rb["total_commands"])
d_evict = max(0, ra["evicted"] - rb["evicted"])
d_hgetall = max(0, ra["cmds"].get("hgetall", 0) - rb["cmds"].get("hgetall", 0))
d_get = max(0, ra["cmds"].get("get", 0) - rb["cmds"].get("get", 0))
d_evalsha = max(0, ra["cmds"].get("evalsha", 0) - rb["cmds"].get("evalsha", 0))

# Postmaster retry / fallback deltas (after - before)
d_offline_fallback = int(round(prom_delta("postmaster", "cheeseim_delivery_retry_total", ('action="offline_fallback"',))))
d_queue_saturated = int(round(prom_delta("postmaster", "cheeseim_delivery_retry_total", ('reason="queue_saturated"', 'action="offline_fallback"'))))
d_fb_timeout = int(round(prom_delta("postmaster", "cheeseim_delivery_retry_total", ('reason="timeout"', 'action="offline_fallback"'))))

# Postoffice overload / queue-full deltas (after - before)
d_status_qfull = int(round(prom_delta("postoffice", "cheeseim_gateway_event_total", ('event="status_queue_full"',))))
d_sp_qfull = int(round(prom_delta("postoffice", "cheeseim_gateway_event_total", ('event="send_prepare_queue_full"',))))
d_sp_qtimeout = int(round(prom_delta("postoffice", "cheeseim_gateway_event_total", ('event="send_prepare_queue_timeout"',))))
d_biz_qfull = int(round(prom_delta("postoffice", "cheeseim_gateway_event_total", ('event="business_queue_full"',))))

# Postoffice stage / Kafka publish / send-prepare wait avg deltas (after - before)
gw_ing_ms, gw_ing_n = prom_avg_ms("postoffice", "cheeseim_message_stage_latency_seconds", ('stage="gateway_ingress"',))
kafka_pub_ms, kafka_pub_n = prom_avg_ms("postoffice", "cheeseim_queue_publish_latency_seconds", ('backend="kafka"',))
sp_wait_ms, sp_wait_n = prom_avg_ms("postoffice", "cheeseim_gateway_send_prepare_wait_seconds")

# Postbook Redis GET / EVALSHA deltas (after - before)
pb_get_ms, pb_get_n = prom_avg_ms("postbook", "lettuce_seconds", ('db_operation="GET"',))
pb_eval_ms, pb_eval_n = prom_avg_ms("postbook", "lettuce_seconds", ('db_operation="EVALSHA"',))

prom_deltas_obj = {
    "postoffice": {
        "status_queue_full": d_status_qfull,
        "send_prepare_queue_full": d_sp_qfull,
        "send_prepare_queue_timeout": d_sp_qtimeout,
        "business_queue_full": d_biz_qfull,
        "gateway_ingress_avg_ms": round(gw_ing_ms, 3) if gw_ing_ms is not None else None,
        "gateway_ingress_count": gw_ing_n,
        "kafka_publish_avg_ms": round(kafka_pub_ms, 3) if kafka_pub_ms is not None else None,
        "kafka_publish_count": kafka_pub_n,
        "send_prepare_wait_avg_ms": round(sp_wait_ms, 3) if sp_wait_ms is not None else None,
        "send_prepare_wait_count": sp_wait_n,
    },
    "postbook": {
        "redis_get_avg_ms": round(pb_get_ms, 3) if pb_get_ms is not None else None,
        "redis_get_count": pb_get_n,
        "redis_evalsha_avg_ms": round(pb_eval_ms, 3) if pb_eval_ms is not None else None,
        "redis_evalsha_count": pb_eval_n,
    },
    "postmaster": {
        "offline_fallback": d_offline_fallback,
        "offline_fallback_queue_saturated": d_queue_saturated,
        "offline_fallback_timeout": d_fb_timeout,
    },
}
with open(os.path.join(out_dir, "prom-deltas.json"), "w", encoding="utf-8") as f:
    json.dump(prom_deltas_obj, f, indent=2, ensure_ascii=False)

def fmt_ms(v):
    return "-" if v is None else f"{v:.2f}ms"

def fmt_op(v, n):
    return "-" if v is None or n == 0 else f"{v:.2f}ms/{n}"

prom_summary = (
    f"qfull(st={d_status_qfull},sp={d_sp_qfull},spto={d_sp_qtimeout},biz={d_biz_qfull}), "
    f"gw_ing={fmt_ms(gw_ing_ms)}, kafka={fmt_ms(kafka_pub_ms)}, sp_wait={fmt_ms(sp_wait_ms)}, "
    f"pb_redis(GET={fmt_op(pb_get_ms, pb_get_n)},EVAL={fmt_op(pb_eval_ms, pb_eval_n)}), "
    f"pm_fb={d_offline_fallback}(qsat={d_queue_saturated},to={d_fb_timeout})"
)

summaries = sorted([
    os.path.join(out_dir, f) for f in os.listdir(out_dir)
    if f.endswith(".json") and (f == "summary.json" or f.startswith("summary-"))
])

conns_ok = conns_target = accepted = deliv_recv = deliv_exp = grp_deliv_att = 0
auth_p99s, ack_p99s, e2e_p99s = [], [], []
err_codes = {}
passed_all = (exit_code == "0")
reasons = []
for sp in summaries:
    with open(sp, encoding="utf-8") as f:
        s = json.load(f)
    conns_target += int(s.get("targetConnections", 0))
    conns_ok += int(s.get("authOk", 0))
    accepted += int(s.get("brokerAccepted", 0))
    deliv_recv += int(s.get("receivedUnique", 0))
    deliv_exp += int(s.get("expectedDeliveries", 0))
    grp_deliv_att += int(s.get("groupDeliveryAckAttempted", 0))
    auth_p99s.append(float((s.get("authLatency") or {}).get("p99Ms", 0)))
    ack_p99s.append(float((s.get("brokerAckLatency") or {}).get("p99Ms", 0)))
    e2e_p99s.append(float((s.get("e2eDeliveryLatency") or {}).get("p99Ms", 0)))
    for k, v in (s.get("serverErrorCodes") or {}).items():
        err_codes[k] = err_codes.get(k, 0) + int(v)
    if s.get("passed") is False:
        passed_all = False
    for r in s.get("failureReasons") or []:
        if r not in reasons:
            reasons.append(r)

def fmt_range(vals):
    if not vals:
        return "-"
    lo, hi = min(vals), max(vals)
    return f"{lo:.1f}" if abs(hi - lo) < 0.05 else f"{lo:.1f}-{hi:.1f}"

cmds_per_msg = f"{d_total / accepted:.2f}" if accepted > 0 else "-"
cmds_per_deliv = f"{d_total / deliv_recv:.2f}" if deliv_recv > 0 else "-"
status = "PASS" if (passed_all and audit_status in ("PASS", "N/A") and d_evict == 0 and grp_deliv_att == 0) else "FAIL"
err_str = ",".join(f"{k}:{v}" for k, v in sorted(err_codes.items())) if err_codes else ""
extra = "; ".join([x for x in [note, f"errs({err_str})" if err_str else "", "; ".join(reasons[:3])] if x])

row = [
    case_id, status, f"{conns_ok}/{conns_target}",
    str(accepted), f"{deliv_recv}/{deliv_exp}",
    fmt_range(auth_p99s), fmt_range(ack_p99s), fmt_range(e2e_p99s),
    cmds_per_msg, cmds_per_deliv,
    f"HGETALL={d_hgetall},GET={d_get},EVALSHA={d_evalsha},evict={d_evict},mem={ra['mem_mb']:.1f}MB",
    prom_summary, audit_status, extra
]
with open(tsv_path, "a", encoding="utf-8") as f:
    f.write("\t".join(row) + "\n")
print(f"[RESULT] {case_id}: {status} | conns={row[2]} | acc={accepted} | deliv={row[4]} | authP99={row[5]}ms | ackP99={row[6]}ms | e2eP99={row[7]}ms | cmds/msg={cmds_per_msg} | cmds/deliv={cmds_per_deliv} | {prom_summary} | PG={audit_status} | {extra}")
PY
}

run_single_loadgen() {
  local case_id="$1"
  local do_audit="$2"
  local guard_enabled="$3"
  local note="$4"
  shift 4

  should_run "${case_id}" || return 0
  local out_dir="${OUT_ROOT}/${case_id}"
  mkdir -p "${out_dir}"
  local abort_flag="${out_dir}/guard-breach.txt"
  local target_pids_file="${out_dir}/loadgen.pids"
  : > "${target_pids_file}"

  echo ""
  echo "============================================================"
  echo "[CASE] ${case_id} (${note})"
  echo "============================================================"

  snapshot_prom "${out_dir}" "before"
  snapshot_redis "${out_dir}/redis-before.txt"
  local sampler_pid
  sampler_pid="$(start_sampler "${out_dir}/sys-sample.log" "${abort_flag}" "${guard_enabled}" "${target_pids_file}")"
  ACTIVE_SYS_SAMPLER_PID="${sampler_pid}"

  ACTIVE_JSTACK_SAMPLER_PID=""
  if [[ "${BENCH_ACTIVE_JSTACK}" == "true" ]]; then
    local jstack_delay
    jstack_delay="$(extract_loadgen_jstack_delay "$@")"
    echo "[jstack-active] scheduled mid-run sampling: delay=${jstack_delay}s interval=${BENCH_JSTACK_INTERVAL_SEC}s count=${BENCH_JSTACK_COUNT}"
    start_midrun_jstack_sampler "${out_dir}" "${jstack_delay}"
  fi

  local ec=0
  "${LOADGEN_BIN}" \
    --run-id "std-${case_id}-${TS}" \
    --user-prefix "u${case_id//_/}" \
    --mode "standard" \
    --addrs "${TCP_ADDR}" \
    --token-secret "${CHEESEIM_TOKEN_SECRET}" \
    --token-issuer "${CHEESEIM_TOKEN_ISSUER}" \
    --server-secret "${CHEESEIM_SERVER_API_SECRET}" \
    --api-base "${API_BASE}" \
    --summary-out "${out_dir}/summary.json" \
    "$@" > "${out_dir}/loadgen.log" 2>&1 &
  local lg_pid=$!
  echo "${lg_pid}" > "${target_pids_file}"
  wait "${lg_pid}" || ec=$?

  stop_midrun_jstack_sampler "${ACTIVE_JSTACK_SAMPLER_PID}"
  ACTIVE_JSTACK_SAMPLER_PID=""
  kill "${sampler_pid}" 2>/dev/null || true
  wait "${sampler_pid}" 2>/dev/null || true
  ACTIVE_SYS_SAMPLER_PID=""

  summarize_active_jstack "${out_dir}"

  snapshot_prom "${out_dir}" "after"
  snapshot_redis "${out_dir}/redis-after.txt"
  snapshot_kafka_lag "${out_dir}/kafka-lag-after.txt"

  if (( ec != 0 )) || [[ -s "${abort_flag}" ]]; then
    if ! compgen -G "${out_dir}/jstack-active-*.txt" >/dev/null; then
      capture_jstack "${out_dir}"
    fi
  fi

  local audit_status="N/A"
  if [[ "${do_audit}" == "true" && -s "${out_dir}/summary.json" ]]; then
    if bash "${SCRIPT_DIR}/verify-postgres.sh" "${out_dir}/summary.json" > "${out_dir}/pg-audit.txt" 2>&1; then
      audit_status="PASS"
    else
      audit_status="FAIL"
    fi
  fi

  local final_note="${note}"
  if [[ -s "${abort_flag}" ]]; then
    final_note="${final_note}; $(head -n 1 "${abort_flag}")"
  fi
  record_single_case "${case_id}" "${out_dir}" "${ec}" "${audit_status}" "${final_note}"
  wait_cleanup_drain
}

run_parallel_normal_groups() {
  local case_id="$1"
  local group_count="$2"
  local group_size="$3"
  local rate_per_group="$4"
  local hold_or_stages_flag="$5"
  local hold_or_stages_val="$6"
  local read_ratio="$7"
  local note="$8"

  should_run "${case_id}" || return 0
  local out_dir="${OUT_ROOT}/${case_id}"
  mkdir -p "${out_dir}"
  local abort_flag="${out_dir}/guard-breach.txt"
  local target_pids_file="${out_dir}/loadgen.pids"
  : > "${target_pids_file}"

  echo ""
  echo "============================================================"
  echo "[CASE] ${case_id} (${group_count}x${group_size} normal-group, ${note})"
  echo "============================================================"

  snapshot_prom "${out_dir}" "before"
  snapshot_redis "${out_dir}/redis-before.txt"
  local sampler_pid
  sampler_pid="$(start_sampler "${out_dir}/sys-sample.log" "${abort_flag}" "true" "${target_pids_file}")"
  ACTIVE_SYS_SAMPLER_PID="${sampler_pid}"

  ACTIVE_JSTACK_SAMPLER_PID=""
  if [[ "${BENCH_ACTIVE_JSTACK}" == "true" ]]; then
    local load_kind="hold"
    if [[ "${hold_or_stages_flag}" == "--rate-stages" ]]; then
      load_kind="stages"
    fi
    local jstack_delay
    jstack_delay="$(compute_midrun_jstack_delay "15s" "${load_kind}" "${hold_or_stages_val}")"
    echo "[jstack-active] scheduled mid-run sampling: delay=${jstack_delay}s interval=${BENCH_JSTACK_INTERVAL_SEC}s count=${BENCH_JSTACK_COUNT}"
    start_midrun_jstack_sampler "${out_dir}" "${jstack_delay}"
  fi

  local pids=()
  local read_args=(--send-read-ack=false)
  if [[ "${read_ratio}" != "0" ]]; then
    read_args=(--send-read-ack=true --group-read-ratio "${read_ratio}" --group-read-ack-interval 250ms)
  fi

  local i
  for i in $(seq 1 "${group_count}"); do
    local rate_args=()
    if [[ "${hold_or_stages_flag}" == "--rate-stages" ]]; then
      rate_args=(--rate-stages "${hold_or_stages_val}")
    else
      rate_args=(--rate "${rate_per_group}" --hold "${hold_or_stages_val}")
    fi
    "${LOADGEN_BIN}" \
      --run-id "std-${case_id}-g${i}-${TS}" \
      --user-prefix "u${case_id//_/}g${i}" \
      --mode "standard" \
      --scenario normal-group \
      --addrs "${TCP_ADDR}" \
      --local-ips "${LOCAL_IPS_5W}" \
      --connections "${group_size}" \
      --group-size "${group_size}" \
      --ramp 15s \
      --drain 25s \
      --heartbeat 30s \
      --payload-bytes 64 \
      --send-delivery-ack=false \
      "${read_args[@]}" \
      "${rate_args[@]}" \
      --progress-interval 5s \
      --token-secret "${CHEESEIM_TOKEN_SECRET}" \
      --token-issuer "${CHEESEIM_TOKEN_ISSUER}" \
      --server-secret "${CHEESEIM_SERVER_API_SECRET}" \
      --api-base "${API_BASE}" \
      --summary-out "${out_dir}/summary-g${i}.json" \
      > "${out_dir}/loadgen-g${i}.log" 2>&1 &
    local gp=$!
    pids+=("${gp}")
    echo "${gp}" >> "${target_pids_file}"
  done

  local ec=0
  for p in "${pids[@]}"; do
    wait "${p}" || ec=1
  done

  stop_midrun_jstack_sampler "${ACTIVE_JSTACK_SAMPLER_PID}"
  ACTIVE_JSTACK_SAMPLER_PID=""
  kill "${sampler_pid}" 2>/dev/null || true
  wait "${sampler_pid}" 2>/dev/null || true
  ACTIVE_SYS_SAMPLER_PID=""

  summarize_active_jstack "${out_dir}"

  snapshot_prom "${out_dir}" "after"
  snapshot_redis "${out_dir}/redis-after.txt"
  snapshot_kafka_lag "${out_dir}/kafka-lag-after.txt"
  if (( ec != 0 )) || [[ -s "${abort_flag}" ]]; then
    if ! compgen -G "${out_dir}/jstack-active-*.txt" >/dev/null; then
      capture_jstack "${out_dir}"
    fi
  fi

  local audit_status="PASS"
  for i in $(seq 1 "${group_count}"); do
    if [[ -s "${out_dir}/summary-g${i}.json" ]]; then
      if ! bash "${SCRIPT_DIR}/verify-postgres.sh" "${out_dir}/summary-g${i}.json" > "${out_dir}/pg-audit-g${i}.txt" 2>&1; then
        audit_status="FAIL"
      fi
    else
      audit_status="FAIL"
    fi
  done

  local final_note="${note}"
  if [[ -s "${abort_flag}" ]]; then
    final_note="${final_note}; $(head -n 1 "${abort_flag}")"
  fi
  record_single_case "${case_id}" "${out_dir}" "${ec}" "${audit_status}" "${final_note}"
  wait_cleanup_drain
}

run_stage_s0() {
  run_single_loadgen "T0" "true" "false" "20连单聊冒烟(deliv+read)" \
    --scenario direct --connections 20 --ramp 2s --hold 15s --drain 5s --rate 10 \
    --heartbeat 15s --send-delivery-ack=true --send-read-ack=true

  run_single_loadgen "warmup" "true" "false" "2k单聊预热(4k/s×15s)" \
    --scenario direct --connections 2000 --ramp 5s --hold 15s --drain 10s --rate 4000 \
    --heartbeat 30s --send-delivery-ack=true --delivery-ack-interval 250ms --send-read-ack=false \
    --progress-interval 5s

  run_single_loadgen "S0_nodeliv" "true" "false" "2k单聊纯收发(5k/s×20s,验证<=14cmds/msg)" \
    --scenario direct --connections 2000 --ramp 5s --hold 20s --drain 10s --rate 5000 \
    --heartbeat 30s --send-delivery-ack=false --send-read-ack=false --progress-interval 5s

  run_single_loadgen "S0_deliv" "true" "false" "2k单聊高吞吐(10k/s×22s,250ms合并送达)" \
    --scenario direct --connections 2000 --ramp 5s --hold 22s --drain 15s --rate 10000 \
    --heartbeat 30s --send-delivery-ack=true --delivery-ack-interval 250ms --send-read-ack=false \
    --progress-interval 5s

  run_parallel_normal_groups "G4_r10" 10 500 10 "--hold" "60s" "0.10" "10x500@10/s,r=10%"
  run_parallel_normal_groups "G4_r30" 10 500 10 "--hold" "60s" "0.30" "10x500@10/s,r=30%(Lettuce池化复测)"

  run_parallel_normal_groups "G5_15" 10 500 15 "--hold" "60s" "0" "10x500@15/s,无已读"
  run_parallel_normal_groups "G5_20" 10 500 20 "--hold" "60s" "0" "10x500@20/s,无已读"
  run_parallel_normal_groups "G5_rampdown" 10 500 0 "--rate-stages" "20:30s,4:120s" "0" "20/s×30s->4/s×120s降压恢复"

  run_single_loadgen "G7_2k" "true" "false" "2k混合(500/s×30s,双端+普通群+超级群)" \
    --scenario mixed --connections 2000 --ramp 8s --hold 30s --drain 20s --rate 500 \
    --heartbeat 30s --send-delivery-ack=true --delivery-ack-interval 250ms --send-read-ack=true \
    --mixed-multi-device-ratio 0.30 --mixed-normal-group-size 200 --mixed-normal-group-rate 10 \
    --mixed-super-group-size 1000 --mixed-super-group-rate 5 --mixed-read-ratio 0.20 \
    --super-group-pull-sample 20 --progress-interval 5s

  run_single_loadgen "R1_reconnect" "false" "false" "1k连接重连风暴+HTTP同步(无control-events)" \
    --scenario reconnect-storm --connections 1000 --ramp 5s --hold 10s --drain 10s --rate 0 \
    --reconnect-rounds 1 --reconnect-storm-ramp 3s --reconnect-http-sync-sample 500 \
    --reconnect-http-concurrency 64
}

run_stage_5w() {
  run_single_loadgen "L1_5w" "false" "true" "5w纯连接心跳(4源IP,3m稳态)" \
    --scenario direct --local-ips "${LOCAL_IPS_5W}" --connections 50000 --ramp 35s \
    --hold "${HOLD_L1_5W:-3m}" --drain 10s --rate 0 --heartbeat 30s \
    --send-delivery-ack=false --send-read-ack=false --progress-interval 15s

  run_single_loadgen "L2_5w" "true" "true" "5w单聊阶梯(1k->2k->3k->5k->1k回落,250ms合并送达)" \
    --scenario direct --local-ips "${LOCAL_IPS_5W}" --connections 50000 --ramp 35s \
    --drain 25s --heartbeat 30s --send-delivery-ack=true --delivery-ack-interval 250ms \
    --send-read-ack=false --rate-stages "${STAGES_L2_5W:-1000:60s,2000:60s,3000:60s,5000:60s,1000:120s}" \
    --progress-interval 10s

  run_single_loadgen "L4_5w" "true" "true" "5k超级群读扩散(100/s×60s,50样本拉取)" \
    --scenario super-group --local-ips "${LOCAL_IPS_5W}" --connections 5000 --group-size 5000 \
    --ramp 15s --hold 60s --drain 20s --rate 100 --heartbeat 30s \
    --send-delivery-ack=false --send-read-ack=true --super-group-pull-sample 50 \
    --progress-interval 10s

  run_single_loadgen "L5_5w" "false" "true" "1w连接重连风暴(2s爬坡=5k/s,500样本HTTP同步)" \
    --scenario reconnect-storm --local-ips "${LOCAL_IPS_5W}" --connections 10000 --ramp 15s \
    --hold 10s --drain 15s --rate 0 --reconnect-rounds 2 --reconnect-storm-ramp 2s \
    --reconnect-http-sync-sample 500 --reconnect-http-concurrency 64

  run_single_loadgen "C_5w" "true" "true" "5w混合(TCP-only,2k/s,30%双端+500普通群@20/s+5k超级群@50/s,r=20%)" \
    --scenario mixed --local-ips "${LOCAL_IPS_5W}" --connections 50000 --ramp 45s \
    --hold "${HOLD_C_5W:-5m}" --drain 30s --rate "${RATE_C_5W:-2000}" --heartbeat 30s \
    --send-delivery-ack=true --delivery-ack-interval 250ms --send-read-ack=true \
    --mixed-multi-device-ratio 0.30 --mixed-normal-group-size 500 --mixed-normal-group-rate 20 \
    --mixed-super-group-size 5000 --mixed-super-group-rate 50 --mixed-read-ratio 0.20 \
    --super-group-pull-sample 50 --progress-interval 15s
}

run_stage_10w() {
  run_single_loadgen "L1_10w" "false" "true" "10w纯连接心跳摸顶(8源IP,3m稳态)" \
    --scenario direct --local-ips "${LOCAL_IPS_10W}" --connections 100000 --ramp 60s \
    --hold "${HOLD_L1_10W:-3m}" --drain 15s --rate 0 --heartbeat 30s \
    --send-delivery-ack=false --send-read-ack=false --progress-interval 15s

  local avail_mb
  avail_mb="$(mem_available_mb)"
  if (( avail_mb < BENCH_MEM_ABORT_MB )) || [[ -s "${OUT_ROOT}/L1_10w/guard-breach.txt" ]]; then
    echo "[STOP] L1_10w 后触及内存保护线 (MemAvailable=${avail_mb}MiB < ${BENCH_MEM_ABORT_MB}MiB)，停止后续 10w 发压"
    return 0
  fi

  run_single_loadgen "L2_10w" "true" "true" "10w单聊阶梯摸顶(1k->2k->3k->5k,250ms合并送达)" \
    --scenario direct --local-ips "${LOCAL_IPS_10W}" --connections 100000 --ramp 60s \
    --drain 30s --heartbeat 30s --send-delivery-ack=true --delivery-ack-interval 250ms \
    --send-read-ack=false --rate-stages "${STAGES_L2_10W:-1000:60s,2000:60s,3000:60s,5000:60s}" \
    --progress-interval 10s

  avail_mb="$(mem_available_mb)"
  if (( avail_mb < BENCH_MEM_ABORT_MB )) || [[ -s "${OUT_ROOT}/L2_10w/guard-breach.txt" ]]; then
    echo "[STOP] L2_10w 后触及内存保护线 (MemAvailable=${avail_mb}MiB < ${BENCH_MEM_ABORT_MB}MiB)，跳过 C_10w"
    return 0
  fi

  run_single_loadgen "C_10w" "true" "true" "10w混合摸顶(TCP-only,3k/s,30%双端+500普通群@20/s+5k超级群@50/s,r=20%)" \
    --scenario mixed --local-ips "${LOCAL_IPS_10W}" --connections 100000 --ramp 60s \
    --hold "${HOLD_C_10W:-3m}" --drain 30s --rate "${RATE_C_10W:-3000}" --heartbeat 30s \
    --send-delivery-ack=true --delivery-ack-interval 250ms --send-read-ack=true \
    --mixed-multi-device-ratio 0.30 --mixed-normal-group-size 500 --mixed-normal-group-rate 20 \
    --mixed-super-group-size 5000 --mixed-super-group-rate 50 --mixed-read-ratio 0.20 \
    --super-group-pull-sample 50 --progress-interval 15s
}

generate_report() {
  {
    echo "# 独立微服务 (standard / 5 JVMs) Linux 压测报告"
    echo ""
    echo "- **时间**：$(date -Iseconds)"
    echo "- **Git Commit**：\`${GIT_SHA}\`（dirty files: \`${GIT_DIRTY}\`）"
    echo "- **部署形态**：5 独立微服务 JVM（\`postoffice\` / \`postmaster\` / \`postbook\` / \`postman\` / \`postdesk\`，\`cluster\` profile + 远程 Dubbo + 跨进程 Netty DirectPush \`:5149\` + Kafka KRaft ${KAFKA_TOPIC_PARTITIONS}p + Consul + PG + Redis）"
    echo "- **宿主机**：\`$(uname -sr)\`，\`$(nproc)\` Core，\`$(free -h | awk '/^Mem:/ {print $2}')\` RAM，\`ulimit -n=$(ulimit -n)\`"
    echo "- **JVM**：\`$(resolve_java25)\`，\`postoffice(${POSTOFFICE_JVM_OPTS})\` / \`postmaster(${POSTMASTER_JVM_OPTS})\` / \`postbook(${POSTBOOK_JVM_OPTS})\` / \`postman(${POSTMAN_JVM_OPTS})\` / \`postdesk(${POSTDESK_JVM_OPTS})\`"
    local pg_ver redis_ver consul_ver
    pg_ver="$(postgres --version 2>/dev/null || psql --version 2>/dev/null || echo 'PostgreSQL (external)')"
    redis_ver="$(redis-server --version 2>/dev/null || redis-cli -h "${SPRING_DATA_REDIS_HOST}" -p "${SPRING_DATA_REDIS_PORT}" INFO server 2>/dev/null | awk -F: '/^redis_version:/{gsub(/\r/,"",$2); print "Redis " $2}' || echo 'Redis (external)')"
    consul_ver="$(${CONSUL_BIN:-consul} --version 2>/dev/null | head -n 1 || echo 'Consul (external)')"
    echo "- **中间件**：\`${pg_ver}\`（隔离库 \`${BENCH_DB_NAME}\`，每服务池 \`${CHEESEIM_MICROSERVICES_POSTGRES_MAX_POOL_SIZE}\`）+ \`${redis_ver}\` + Kafka KRaft（\`${KAFKA_HEAP_OPTS}\`，${KAFKA_TOPIC_PARTITIONS}p）+ \`${consul_ver}\`"
    echo "- **产物目录**：\`${OUT_ROOT}\`"
    echo ""
    echo "| 批次 | 结论 | 建连/目标 | 受理数 | 投递/预期 | AUTH P99 (ms) | ACK P99 (ms) | E2E P99 (ms) | Redis cmds/msg | Redis cmds/deliv | Redis 摘要 | Prom 增量 (after-before) | PG 核账 | 备注 |"
    echo "| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- | --- | --- |"
    if [[ -f "${RESULTS_TSV}" ]]; then
      while IFS=$'\t' read -r c1 c2 c3 c4 c5 c6 c7 c8 c9 c10 c11 c12 c13 c14; do
        echo "| \`${c1}\` | **${c2}** | ${c3} | ${c4} | ${c5} | ${c6} | ${c7} | ${c8} | ${c9} | ${c10} | ${c11} | ${c12} | ${c13} | ${c14} |"
      done < "${RESULTS_TSV}"
    fi
    echo ""
    echo "> 未覆盖项说明（对齐 \`CAPACITY_PLAN.md §4.3\`）：\`C_5w\` / \`C_10w\` 当前为 TCP-only 混合负载，未覆盖 30% WebSocket 并发、25% 离线目标 + Mock Push Server 以及 2% 并发撤回/踢群/媒体预签名注入。"
  } > "${REPORT_MD}"
  echo ""
  echo "=== 压测汇总报告已生成: ${REPORT_MD} ==="
  cat "${REPORT_MD}"
}

cleanup() {
  stop_midrun_jstack_sampler "${ACTIVE_JSTACK_SAMPLER_PID}"
  ACTIVE_JSTACK_SAMPLER_PID=""
  if [[ -n "${ACTIVE_SYS_SAMPLER_PID}" ]]; then
    kill "${ACTIVE_SYS_SAMPLER_PID}" 2>/dev/null || true
    wait "${ACTIVE_SYS_SAMPLER_PID}" 2>/dev/null || true
    ACTIVE_SYS_SAMPLER_PID=""
  fi
  if [[ "${BENCH_STOP_ON_EXIT}" == "true" ]]; then
    bash "${SCRIPT_DIR}/03-start-microservices.sh" stop || true
  fi
  if [[ "${STARTED_KAFKA}" == "true" && -n "${KAFKA_PID}" ]]; then
    if kill -0 "${KAFKA_PID}" 2>/dev/null; then
      echo "停止 Kafka KRaft (pid=${KAFKA_PID})..."
      kill -TERM "${KAFKA_PID}" 2>/dev/null || true
      for _ in $(seq 1 25); do
        kill -0 "${KAFKA_PID}" 2>/dev/null || break
        sleep 1
      done
      kill -0 "${KAFKA_PID}" 2>/dev/null && kill -9 "${KAFKA_PID}" 2>/dev/null || true
    fi
  fi
  if [[ "${STARTED_CONSUL}" == "true" && -n "${CONSUL_PID}" ]]; then
    if kill -0 "${CONSUL_PID}" 2>/dev/null; then
      echo "停止 Consul (pid=${CONSUL_PID})..."
      kill -TERM "${CONSUL_PID}" 2>/dev/null || true
      for _ in $(seq 1 10); do
        kill -0 "${CONSUL_PID}" 2>/dev/null || break
        sleep 1
      done
      kill -0 "${CONSUL_PID}" 2>/dev/null && kill -9 "${CONSUL_PID}" 2>/dev/null || true
    fi
  fi
  if [[ "${STARTED_REDIS}" == "true" && -n "${REDIS_PID}" ]]; then
    kill "${REDIS_PID}" 2>/dev/null || true
  fi
  if [[ "${STARTED_PG}" == "true" ]]; then
    "${PG_BIN_DIR}/pg_ctl" -D "${PG_DATA_DIR}" -m fast stop >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

ensure_middleware
build_artifacts
restart_microservices

case "${STAGE}" in
  s0)  run_stage_s0 ;;
  5w)  run_stage_5w ;;
  10w) run_stage_10w ;;
  all)
    run_stage_s0
    run_stage_5w
    run_stage_10w
    ;;
esac

generate_report
