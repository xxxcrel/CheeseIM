#!/usr/bin/env bash
# CheeseIM bootstrap-all (all-in-one) 完整压测编排脚本。
# 对齐 server/docs/architecture/BENCHMARKS.md 与 server/perf/CAPACITY_PLAN.md：
#   - s0  : 冒烟 + 预热 + 热路径 Redis 命令预算 + §20.3–20.5 同口径回归 (S0/G4_r10/G4_r30/G5_15/G5_20/G5_rampdown/G7_2k/R1)
#   - 5w  : S1 5w 连接基线 (L1_5w / L2_5w / L3_5w / L4_5w / L5_5w / C_5w)
#   - 10w : S2 10w 单机摸顶探测 (L1_10w / L2_10w / C_10w，触及资源或门禁中止线自动留证停测)
#   - all : 顺序执行 s0 -> 5w -> 10w 并汇总 Markdown 报告。
#
# 用法：
#   bash server/perf/tcp-1w/05-run-all-in-one-benchmark.sh <s0|5w|10w|all> [case_filter]
# 可选环境变量（机器专属覆盖可放在 git-ignored 的 server/perf/tcp-1w/local.env，或由 BENCH_LOCAL_ENV 指定）：
#   BENCH_LOCAL_ENV=...               自定义本机覆盖文件（默认加载同目录 local.env）
#   BENCH_DB_NAME=cheese_im_bench_xxx 隔离测试库名（默认按时间戳自动新建）
#   BENCH_AUTO_MW=false               是否自动拉起本机 PG/Redis（默认 false，直连已启动实例；
#                                     为 true 时需通过环境/local.env 提供 PG_BIN_DIR/PG_DATA_DIR/PG_LOG_FILE/REDIS_BIN_DIR）
#   BENCH_STOP_ON_EXIT=true           结束后是否停止 bootstrap-all（默认 true）
#   BENCH_MEM_ABORT_MB=3072           宿主机 MemAvailable 强制中止线（MiB）
#   BENCH_OUT_DIR=...                 自定义产物目录
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# 先加载可选本机覆盖，再应用 benchmark 高并发默认值（调用方环境变量始终优先生效）。
if [[ -f "${BENCH_LOCAL_ENV:-${SCRIPT_DIR}/local.env}" ]]; then
  # shellcheck disable=SC1090
  source "${BENCH_LOCAL_ENV:-${SCRIPT_DIR}/local.env}"
fi
export CHEESEIM_ALL_IN_ONE_POSTGRES_MAX_POOL_SIZE="${CHEESEIM_ALL_IN_ONE_POSTGRES_MAX_POOL_SIZE:-64}"
export CHEESEIM_ALL_IN_ONE_POSTGRES_MIN_IDLE="${CHEESEIM_ALL_IN_ONE_POSTGRES_MIN_IDLE:-16}"
export CHEESEIM_POSTOFFICE_MAX_CONNECTIONS="${CHEESEIM_POSTOFFICE_MAX_CONNECTIONS:-100000}"
export CHEESEIM_POSTOFFICE_AUTH_RATE_LIMIT_PER_SECOND="${CHEESEIM_POSTOFFICE_AUTH_RATE_LIMIT_PER_SECOND:-20000}"
export CHEESEIM_POSTOFFICE_AUTH_RATE_LIMIT_BURST="${CHEESEIM_POSTOFFICE_AUTH_RATE_LIMIT_BURST:-20000}"
export CHEESEIM_POSTOFFICE_BUSINESS_QUEUE_CAPACITY="${CHEESEIM_POSTOFFICE_BUSINESS_QUEUE_CAPACITY:-40000}"
export CHEESEIM_OBJECT_STORAGE_PROVIDER="${CHEESEIM_OBJECT_STORAGE_PROVIDER:-local}"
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
OUT_ROOT="${BENCH_OUT_DIR:-${SERVER_DIR}/perf/artifacts/all-in-one-${GIT_SHA}-${TS}}"
mkdir -p "${OUT_ROOT}/tmp"
export TMPDIR="${OUT_ROOT}/tmp"

BENCH_AUTO_MW="${BENCH_AUTO_MW:-false}"
BENCH_STOP_ON_EXIT="${BENCH_STOP_ON_EXIT:-true}"
BENCH_MEM_ABORT_MB="${BENCH_MEM_ABORT_MB:-3072}"
STARTED_PG="false"
STARTED_REDIS="false"
REDIS_PID=""
BENCH_DB_NAME="${BENCH_DB_NAME:-cheese_im_bench_${TS//-/_}}"
PG_HOST="${BENCH_PG_HOST:-127.0.0.1}"
PG_PORT="${BENCH_PG_PORT:-5432}"
TCP_ADDR="${TCP_ADDR:-127.0.0.1:5148}"
API_BASE="${CHEESEIM_API_BASE:-http://127.0.0.1:18079}"
MGMT_PORT="${MGMT_PORT:-19079}"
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

export CHEESEIM_STORAGE_TYPE="postgres"
export CHEESEIM_BUSINESS_STORAGE_TYPE="postgres"
export CHEESEIM_HISTORY_STORAGE_TYPE="postgres"
export CHEESEIM_POSTGRES_URL="jdbc:postgresql://${PG_HOST}:${PG_PORT}/${BENCH_DB_NAME}"
export ALL_IN_ONE_HEAP="${ALL_IN_ONE_HEAP:--Xms4g -Xmx6g}"
export ALL_IN_ONE_DIRECT="${ALL_IN_ONE_DIRECT:--XX:MaxDirectMemorySize=2g}"
export CHEESEIM_API_BASE="${API_BASE}"

port_open() {
  timeout 1 bash -c "exec 3<>/dev/tcp/$1/$2" 2>/dev/null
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

ensure_middleware() {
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

  local jar
  if ! jar="$(find_boot_jar "runtime/bootstrap-all")" || [[ "${BENCH_REBUILD_JAR:-false}" == "true" ]]; then
    echo "=== 构建 bootstrap-all bootJar ==="
    local java_bin java_home
    java_bin="$(resolve_java25)"
    java_home="$(cd "$(dirname "${java_bin}")/.." && pwd)"
    (cd "${SERVER_DIR}" && JAVA_HOME="${java_home}" ./gradlew :bootstrap-all:bootJar)
  fi
}

restart_bootstrap_all() {
  echo "=== 重启 bootstrap-all (DB=${BENCH_DB_NAME}, heap=${ALL_IN_ONE_HEAP}, maxConns=${CHEESEIM_POSTOFFICE_MAX_CONNECTIONS}) ==="
  bash "${SCRIPT_DIR}/02-start-all-in-one.sh" stop || true
  rm -rf "${RUNTIME_DIR}/all-in-one/chronicle-queue"
  redis-cli -h "${SPRING_DATA_REDIS_HOST}" -p "${SPRING_DATA_REDIS_PORT}" FLUSHDB >/dev/null
  redis-cli -h "${SPRING_DATA_REDIS_HOST}" -p "${SPRING_DATA_REDIS_PORT}" CONFIG RESETSTAT >/dev/null
  bash "${SCRIPT_DIR}/02-start-all-in-one.sh" start
}

get_bootstrap_pid() {
  local pid_file="${RUNTIME_DIR}/all-in-one/bootstrap-all.pid"
  [[ -f "${pid_file}" ]] && cat "${pid_file}" || true
}

get_jcmd_bin() {
  local java_bin
  java_bin="$(resolve_java25)"
  echo "$(dirname "${java_bin}")/jcmd"
}

capture_jstack() {
  local out_dir="$1"
  local pid jcmd_bin
  pid="$(get_bootstrap_pid)"
  jcmd_bin="$(get_jcmd_bin)"
  [[ -n "${pid}" ]] && kill -0 "${pid}" 2>/dev/null || return 0
  for i in 1 2 3 4 5; do
    "${jcmd_bin}" "${pid}" Thread.print > "${out_dir}/jstack-${i}.txt" 2>&1 || true
    sleep 1
  done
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
  local out_file="$1"
  curl -fsS --max-time 5 "http://127.0.0.1:${MGMT_PORT}/actuator/prometheus" > "${out_file}" 2>/dev/null || true
}

wait_cleanup_drain() {
  # 等待前一批次大规模断连后的活跃连接与 postoffice 断连批清理队列排空，避免拖累下一批次首 10s。
  local max_wait="${BENCH_CLEANUP_WAIT_SEC:-25}"
  local started_ms
  started_ms="$(date +%s%3N)"
  local waited=0
  local active="0"
  local cleanup_depth="0"
  while (( waited < max_wait )); do
    local prom
    prom="$(curl -fsS --max-time 2 "http://127.0.0.1:${MGMT_PORT}/actuator/prometheus" 2>/dev/null || true)"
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
  echo "[cleanup] drain finished in ${elapsed_ms}ms (waited=${waited}s, active=${active}, cleanup_queue_depth=${cleanup_depth})"
}

mem_available_mb() {
  awk '/^MemAvailable:/ {printf "%d", $2/1024}' /proc/meminfo
}

start_sampler() {
  local out_file="$1"
  local abort_flag="$2"
  local guard_enabled="${3:-false}"
  (
    while true; do
      local avail_mb
      avail_mb="$(mem_available_mb)"
      {
        echo "--- $(date -Iseconds) MemAvailable=${avail_mb}MiB ---"
        ss -s 2>/dev/null | head -n 5 || true
        grep -E '^TCP:' /proc/net/sockstat 2>/dev/null || true
        free -m | head -n 3
        ps -eo pid,pcpu,pmem,rss,vsz,nlwp,comm --sort=-rss | grep -E 'PID|java|postgres|redis-server|tcp-loadgen' | head -n 12 || true
      } >> "${out_file}"
      if [[ "${guard_enabled}" == "true" && "${avail_mb}" -lt "${BENCH_MEM_ABORT_MB}" ]]; then
        echo "GUARD_BREACH: MemAvailable=${avail_mb}MiB < ${BENCH_MEM_ABORT_MB}MiB" >> "${abort_flag}"
      fi
      sleep 5
    done
  ) </dev/null >/dev/null 2>&1 &
  echo $!
}

should_run() {
  local case_id="$1"
  [[ -z "${CASE_FILTER}" || "${CASE_FILTER}" == "${case_id}" ]]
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

rb = parse_redis(os.path.join(out_dir, "redis-before.txt"))
ra = parse_redis(os.path.join(out_dir, "redis-after.txt"))
d_total = max(0, ra["total_commands"] - rb["total_commands"])
d_evict = max(0, ra["evicted"] - rb["evicted"])
d_hgetall = max(0, ra["cmds"].get("hgetall", 0) - rb["cmds"].get("hgetall", 0))
d_get = max(0, ra["cmds"].get("get", 0) - rb["cmds"].get("get", 0))
d_evalsha = max(0, ra["cmds"].get("evalsha", 0) - rb["cmds"].get("evalsha", 0))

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
    audit_status, extra
]
with open(tsv_path, "a", encoding="utf-8") as f:
    f.write("\t".join(row) + "\n")
print(f"[RESULT] {case_id}: {status} | conns={row[2]} | acc={accepted} | deliv={row[4]} | authP99={row[5]}ms | ackP99={row[6]}ms | e2eP99={row[7]}ms | cmds/msg={cmds_per_msg} | cmds/deliv={cmds_per_deliv} | PG={audit_status} | {extra}")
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

  echo ""
  echo "============================================================"
  echo "[CASE] ${case_id} (${note})"
  echo "============================================================"

  snapshot_prom "${out_dir}/prom-before.txt"
  snapshot_redis "${out_dir}/redis-before.txt"
  local sampler_pid
  sampler_pid="$(start_sampler "${out_dir}/sys-sample.log" "${abort_flag}" "${guard_enabled}")"

  local ec=0
  "${LOADGEN_BIN}" \
    --run-id "aio-${case_id}-${TS}" \
    --user-prefix "u${case_id//_/}" \
    --mode "all-in-one" \
    --addrs "${TCP_ADDR}" \
    --token-secret "${CHEESEIM_TOKEN_SECRET}" \
    --token-issuer "${CHEESEIM_TOKEN_ISSUER}" \
    --server-secret "${CHEESEIM_SERVER_API_SECRET}" \
    --api-base "${API_BASE}" \
    --summary-out "${out_dir}/summary.json" \
    "$@" > "${out_dir}/loadgen.log" 2>&1 || ec=$?

  kill "${sampler_pid}" 2>/dev/null || true
  wait "${sampler_pid}" 2>/dev/null || true

  snapshot_prom "${out_dir}/prom-after.txt"
  snapshot_redis "${out_dir}/redis-after.txt"

  if (( ec != 0 )) || [[ -s "${abort_flag}" ]]; then
    capture_jstack "${out_dir}"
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

  echo ""
  echo "============================================================"
  echo "[CASE] ${case_id} (${group_count}x${group_size} normal-group, ${note})"
  echo "============================================================"

  snapshot_prom "${out_dir}/prom-before.txt"
  snapshot_redis "${out_dir}/redis-before.txt"
  local sampler_pid
  sampler_pid="$(start_sampler "${out_dir}/sys-sample.log" "${abort_flag}" "true")"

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
      --run-id "aio-${case_id}-g${i}-${TS}" \
      --user-prefix "u${case_id//_/}g${i}" \
      --mode "all-in-one" \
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
    pids+=($!)
  done

  local ec=0
  for p in "${pids[@]}"; do
    wait "${p}" || ec=1
  done

  kill "${sampler_pid}" 2>/dev/null || true
  wait "${sampler_pid}" 2>/dev/null || true

  snapshot_prom "${out_dir}/prom-after.txt"
  snapshot_redis "${out_dir}/redis-after.txt"
  if (( ec != 0 )) || [[ -s "${abort_flag}" ]]; then
    capture_jstack "${out_dir}"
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

  record_single_case "${case_id}" "${out_dir}" "${ec}" "${audit_status}" "${note}"
  wait_cleanup_drain
}

run_stage_s0() {
  # 1) T0 冒烟
  run_single_loadgen "T0" "true" "false" "20连单聊冒烟(deliv+read)" \
    --scenario direct --connections 20 --ramp 2s --hold 15s --drain 5s --rate 10 \
    --heartbeat 15s --send-delivery-ack=true --send-read-ack=true

  # 2) warmup (JIT 预热)
  run_single_loadgen "warmup" "true" "false" "2k单聊预热(4k/s×15s)" \
    --scenario direct --connections 2000 --ramp 5s --hold 15s --drain 10s --rate 4000 \
    --heartbeat 30s --send-delivery-ack=true --delivery-ack-interval 250ms --send-read-ack=false \
    --progress-interval 5s

  # 3) S0_nodeliv (热路径预算：无送达 <= 14 cmds/msg)
  run_single_loadgen "S0_nodeliv" "true" "false" "2k单聊纯收发(5k/s×20s,验证<=14cmds/msg)" \
    --scenario direct --connections 2000 --ramp 5s --hold 20s --drain 10s --rate 5000 \
    --heartbeat 30s --send-delivery-ack=false --send-read-ack=false --progress-interval 5s

  # 4) S0_deliv (热路径预算：含送达 <= 20 cmds/msg，对照 §20.3 S0 10k/s)
  run_single_loadgen "S0_deliv" "true" "false" "2k单聊高吞吐(10k/s×22s,250ms合并送达)" \
    --scenario direct --connections 2000 --ramp 5s --hold 22s --drain 15s --rate 10000 \
    --heartbeat 30s --send-delivery-ack=true --delivery-ack-interval 250ms --send-read-ack=false \
    --progress-interval 5s

  # 5) G4_r10 & G4_r30 (对照 §20.5 痛点：Lettuce 池化复测)
  run_parallel_normal_groups "G4_r10" 10 500 10 "--hold" "60s" "0.10" "10x500@10/s,r=10%"
  run_parallel_normal_groups "G4_r30" 10 500 10 "--hold" "60s" "0.30" "10x500@10/s,r=30%(Lettuce池化复测)"

  # 6) G5_15 & G5_20 & G5_rampdown
  run_parallel_normal_groups "G5_15" 10 500 15 "--hold" "60s" "0" "10x500@15/s,无已读"
  run_parallel_normal_groups "G5_20" 10 500 20 "--hold" "60s" "0" "10x500@20/s,无已读"
  run_parallel_normal_groups "G5_rampdown" 10 500 0 "--rate-stages" "20:30s,4:120s" "0" "20/s×30s->4/s×120s降压恢复"

  # 7) G7_2k 混合回归
  run_single_loadgen "G7_2k" "true" "false" "2k混合(500/s×30s,双端+普通群+超级群)" \
    --scenario mixed --connections 2000 --ramp 8s --hold 30s --drain 20s --rate 500 \
    --heartbeat 30s --send-delivery-ack=true --delivery-ack-interval 250ms --send-read-ack=true \
    --mixed-multi-device-ratio 0.30 --mixed-normal-group-size 200 --mixed-normal-group-rate 10 \
    --mixed-super-group-size 1000 --mixed-super-group-rate 5 --mixed-read-ratio 0.20 \
    --super-group-pull-sample 20 --progress-interval 5s

  # 8) R1 重连同步回归
  run_single_loadgen "R1_reconnect" "false" "false" "1k连接重连风暴+HTTP同步(无control-events)" \
    --scenario reconnect-storm --connections 1000 --ramp 5s --hold 10s --drain 10s --rate 0 \
    --reconnect-rounds 1 --reconnect-storm-ramp 3s --reconnect-http-sync-sample 500 \
    --reconnect-http-concurrency 64
}

run_stage_5w() {
  # L1_5w: 5w 纯连接心跳
  run_single_loadgen "L1_5w" "false" "true" "5w纯连接心跳(4源IP,3m稳态)" \
    --scenario direct --local-ips "${LOCAL_IPS_5W}" --connections 50000 --ramp 35s \
    --hold "${HOLD_L1_5W:-3m}" --drain 10s --rate 0 --heartbeat 30s \
    --send-delivery-ack=false --send-read-ack=false --progress-interval 15s

  # L2_5w: 5w 单聊阶梯 + 回落
  run_single_loadgen "L2_5w" "true" "true" "5w单聊阶梯(1k->2k->3k->5k->1k回落,250ms合并送达)" \
    --scenario direct --local-ips "${LOCAL_IPS_5W}" --connections 50000 --ramp 35s \
    --drain 25s --heartbeat 30s --send-delivery-ack=true --delivery-ack-interval 250ms \
    --send-read-ack=false --rate-stages "${STAGES_L2_5W:-1000:60s,2000:60s,3000:60s,5000:60s,1000:120s}" \
    --progress-interval 10s

  # L4_5w: 5k 超级群读扩散
  run_single_loadgen "L4_5w" "true" "true" "5k超级群读扩散(100/s×60s,50样本拉取)" \
    --scenario super-group --local-ips "${LOCAL_IPS_5W}" --connections 5000 --group-size 5000 \
    --ramp 15s --hold 60s --drain 20s --rate 100 --heartbeat 30s \
    --send-delivery-ack=false --send-read-ack=true --super-group-pull-sample 50 \
    --progress-interval 10s

  # L5_5w: 5k/s 断线重连风暴
  run_single_loadgen "L5_5w" "false" "true" "1w连接重连风暴(2s爬坡=5k/s,500样本HTTP同步)" \
    --scenario reconnect-storm --local-ips "${LOCAL_IPS_5W}" --connections 10000 --ramp 15s \
    --hold 10s --drain 15s --rate 0 --reconnect-rounds 2 --reconnect-storm-ramp 2s \
    --reconnect-http-sync-sample 500 --reconnect-http-concurrency 64

  # C_5w: 5w TCP 混合基线（按 CAPACITY_PLAN §4.3 标注未覆盖 WS/离线Mock/并发控制面）
  run_single_loadgen "C_5w" "true" "true" "5w混合(TCP-only,2k/s,30%双端+500普通群@20/s+5k超级群@50/s,r=20%)" \
    --scenario mixed --local-ips "${LOCAL_IPS_5W}" --connections 50000 --ramp 45s \
    --hold "${HOLD_C_5W:-5m}" --drain 30s --rate "${RATE_C_5W:-2000}" --heartbeat 30s \
    --send-delivery-ack=true --delivery-ack-interval 250ms --send-read-ack=true \
    --mixed-multi-device-ratio 0.30 --mixed-normal-group-size 500 --mixed-normal-group-rate 20 \
    --mixed-super-group-size 5000 --mixed-super-group-rate 50 --mixed-read-ratio 0.20 \
    --super-group-pull-sample 50 --progress-interval 15s
}

run_stage_10w() {
  # L1_10w: 10w 纯连接摸顶（8 源 IP）
  run_single_loadgen "L1_10w" "false" "true" "10w纯连接心跳摸顶(8源IP,3m稳态)" \
    --scenario direct --local-ips "${LOCAL_IPS_10W}" --connections 100000 --ramp 60s \
    --hold "${HOLD_L1_10W:-3m}" --drain 15s --rate 0 --heartbeat 30s \
    --send-delivery-ack=false --send-read-ack=false --progress-interval 15s

  # 检查内存与 L1_10w 是否允许继续施压
  local avail_mb
  avail_mb="$(mem_available_mb)"
  if (( avail_mb < BENCH_MEM_ABORT_MB )); then
    echo "[STOP] 10w 纯连接后 MemAvailable=${avail_mb}MiB < ${BENCH_MEM_ABORT_MB}MiB，停止后续 10w 发压"
    return 0
  fi

  # L2_10w: 10w 单聊阶梯摸顶
  run_single_loadgen "L2_10w" "true" "true" "10w单聊阶梯摸顶(1k->2k->3k->5k,250ms合并送达)" \
    --scenario direct --local-ips "${LOCAL_IPS_10W}" --connections 100000 --ramp 60s \
    --drain 30s --heartbeat 30s --send-delivery-ack=true --delivery-ack-interval 250ms \
    --send-read-ack=false --rate-stages "${STAGES_L2_10W:-1000:60s,2000:60s,3000:60s,5000:60s}" \
    --progress-interval 10s

  # C_10w: 10w 混合受控摸顶
  avail_mb="$(mem_available_mb)"
  if (( avail_mb < BENCH_MEM_ABORT_MB )); then
    echo "[STOP] L2_10w 后 MemAvailable=${avail_mb}MiB < ${BENCH_MEM_ABORT_MB}MiB，跳过 C_10w"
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
    echo "# bootstrap-all (all-in-one) Linux 压测报告"
    echo ""
    echo "- **时间**：$(date -Iseconds)"
    echo "- **Git Commit**：\`${GIT_SHA}\`（dirty files: \`${GIT_DIRTY}\`）"
    echo "- **部署形态**：\`bootstrap-all\`（单机同驻，Chronicle 默认分区，Netty 管理口 \`:${MGMT_PORT}\`，Lettuce 连接池开启）"
    echo "- **宿主机**：\`$(uname -sr)\`，\`$(nproc)\` Core，\`$(free -h | awk '/^Mem:/ {print $2}')\` RAM，\`ulimit -n=$(ulimit -n)\`"
    echo "- **JVM**：\`$(resolve_java25)\`，\`${ALL_IN_ONE_HEAP} ${ALL_IN_ONE_DIRECT} -XX:+UseG1GC -XX:MaxGCPauseMillis=50\`"
    local pg_ver redis_ver
    pg_ver="$(postgres --version 2>/dev/null || psql --version 2>/dev/null || echo 'PostgreSQL (external)')"
    redis_ver="$(redis-server --version 2>/dev/null || redis-cli -h "${SPRING_DATA_REDIS_HOST}" -p "${SPRING_DATA_REDIS_PORT}" INFO server 2>/dev/null | awk -F: '/^redis_version:/{gsub(/\r/,"",$2); print "Redis " $2}' || echo 'Redis (external)')"
    echo "- **中间件**：\`${pg_ver}\`（隔离库 \`${BENCH_DB_NAME}\`，池 \`${CHEESEIM_ALL_IN_ONE_POSTGRES_MAX_POOL_SIZE}\`）+ \`${redis_ver}\`"
    echo "- **产物目录**：\`${OUT_ROOT}\`"
    echo ""
    echo "| 批次 | 结论 | 建连/目标 | 受理数 | 投递/预期 | AUTH P99 (ms) | ACK P99 (ms) | E2E P99 (ms) | Redis cmds/msg | Redis cmds/deliv | Redis 摘要 | PG 核账 | 备注 |"
    echo "| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- | --- |"
    if [[ -f "${RESULTS_TSV}" ]]; then
      while IFS=$'\t' read -r c1 c2 c3 c4 c5 c6 c7 c8 c9 c10 c11 c12 c13; do
        echo "| \`${c1}\` | **${c2}** | ${c3} | ${c4} | ${c5} | ${c6} | ${c7} | ${c8} | ${c9} | ${c10} | ${c11} | ${c12} | ${c13} |"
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
  if [[ "${BENCH_STOP_ON_EXIT}" == "true" ]]; then
    bash "${SCRIPT_DIR}/02-start-all-in-one.sh" stop || true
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
restart_bootstrap_all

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
