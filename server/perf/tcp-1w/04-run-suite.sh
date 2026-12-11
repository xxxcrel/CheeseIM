#!/usr/bin/env bash
# 执行 1w TCP 压测套件（T0/T1/T2/T3）并自动采集 Prometheus、系统资源与 Mongo 守恒校验。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=common.env
source "${SCRIPT_DIR}/common.env"

MODE="${1:-}"
SUITE="${2:-T0}"
TCP_ADDR="${TCP_ADDR:-127.0.0.1:5148}"
LOCAL_IPS="${LOCAL_IPS:-}"

if [[ "${MODE}" != "all-in-one" && "${MODE}" != "microservices" ]]; then
  echo "用法: $0 <all-in-one|microservices> <T0|T1|T2|T3|all>" >&2
  exit 2
fi

LOADGEN_BIN="${RUNTIME_DIR}/tcp-loadgen"
mkdir -p "${RUNTIME_DIR}" "${ARTIFACTS_BASE}"

build_loadgen() {
  echo "=== 编译 Go TCP 压测器 ==="
  (cd "${LOADGEN_DIR}" && go build -o "${LOADGEN_BIN}" .)
}

snapshot_prometheus() {
  local out_dir="$1"
  local phase="$2"
  mkdir -p "${out_dir}"
  if [[ "${MODE}" == "all-in-one" ]]; then
    curl -fsS --max-time 5 "http://127.0.0.1:19079/actuator/prometheus" \
      > "${out_dir}/prom-${phase}-all-in-one.txt" 2>/dev/null || true
  else
    local spec svc port
    for spec in "postoffice:19080" "postmaster:19081" "postbox:19082" "postman:19083" "business:19085" "api-server:19079"; do
      svc="${spec%:*}"
      port="${spec##*:}"
      curl -fsS --max-time 5 "http://127.0.0.1:${port}/actuator/prometheus" \
        > "${out_dir}/prom-${phase}-${svc}.txt" 2>/dev/null || true
    done
  fi
}

SAMPLER_PID=""
start_sys_sampler() {
  local out_file="$1"
  (
    while true; do
      {
        echo "--- $(date -Iseconds) ---"
        ss -s 2>/dev/null | head -n 6 || true
        free -m | head -n 3
        ps -eo pid,pcpu,pmem,rss,comm --sort=-rss | grep -E 'PID|java|redis|mongod|kafka|consul|tcp-loadgen' | head -n 15 || true
      } >> "${out_file}"
      sleep 5
    done
  ) </dev/null >/dev/null 2>&1 &
  SAMPLER_PID=$!
}

verify_mongo_conservation() {
  local summary_file="$1"
  local out_file="$2"
  local mongosh_bin=""
  if command -v mongosh >/dev/null 2>&1; then
    mongosh_bin="$(command -v mongosh)"
  elif [[ -x "${HOME}/tools/mongosh/bin/mongosh" ]]; then
    mongosh_bin="${HOME}/tools/mongosh/bin/mongosh"
  fi
  if [[ -z "${mongosh_bin}" ]]; then
    echo "[skip] 未安装 mongosh，跳过 Mongo message_id_mapping 守恒核对" | tee "${out_file}"
    return 0
  fi
  local prefix accepted mongo_count
  prefix="$(grep -o '"clientMsgIdPrefix": *"[^"]*"' "${summary_file}" | head -n 1 | cut -d'"' -f4)"
  accepted="$(grep -o '"brokerAccepted": *[0-9]*' "${summary_file}" | head -n 1 | awk '{print $2}')"
  if [[ -z "${accepted}" || "${accepted}" == "0" ]]; then
    echo "brokerAccepted=0，跳过 Mongo 守恒核对" | tee "${out_file}"
    return 0
  fi
  mongo_count="$("${mongosh_bin}" --quiet "${MONGODB_URI}" --eval "db.message_id_mapping.countDocuments({clientMsgId: /^${prefix}/})" 2>/dev/null | tail -n 1 | tr -d '[:space:]')"
  {
    echo "clientMsgIdPrefix=${prefix}"
    echo "client_brokerAccepted=${accepted}"
    echo "mongo_message_id_mapping=${mongo_count}"
    if [[ "${mongo_count}" == "${accepted}" ]]; then
      echo "conservation=PASS"
    else
      echo "conservation=MISMATCH"
    fi
  } | tee "${out_file}"
}

run_one_case() {
  local case_name="$1"
  local ts run_id out_dir
  ts="$(date +%Y%m%d-%H%M%S)"
  run_id="${MODE}-${case_name}-${ts}"
  out_dir="${ARTIFACTS_BASE}/${run_id}"
  mkdir -p "${out_dir}"

  local args=(
    --run-id "${run_id}"
    --mode "${MODE}"
    --addrs "${TCP_ADDR}"
    --token-secret "${CHEESEIM_TOKEN_SECRET}"
    --token-issuer "${CHEESEIM_TOKEN_ISSUER}"
    --summary-out "${out_dir}/summary.json"
  )
  if [[ -n "${LOCAL_IPS}" ]]; then
    args+=(--local-ips "${LOCAL_IPS}")
  fi

  case "${case_name}" in
    T0)
      args+=(--connections 20 --ramp 2s --hold 20s --drain 5s --rate 10 --heartbeat 15s --send-delivery-ack=true --send-read-ack=true)
      ;;
    T1)
      args+=(--connections 10000 --ramp "${T1_RAMP:-10s}" --hold "${T1_HOLD:-5m}" --drain 5s --rate 0 --heartbeat 30s --send-delivery-ack=false --send-read-ack=false)
      ;;
    T2)
      args+=(--connections 10000 --ramp "${T2_RAMP:-10s}" --hold "${T2_HOLD:-5m}" --drain 15s --rate "${T2_RATE:-500}" --heartbeat 30s --send-delivery-ack=true --send-read-ack=false)
      ;;
    T3)
      args+=(--connections 10000 --ramp "${T3_RAMP:-10s}" --drain 20s --rate-stages "${T3_STAGES:-500:2m,1000:2m,1500:2m,2000:2m}" --heartbeat 30s --send-delivery-ack=true --send-read-ack=false)
      ;;
    *)
      echo "未知用例: ${case_name}（可选: T0|T1|T2|T3|all）" >&2
      exit 2
      ;;
  esac

  local nofile
  nofile="$(ulimit -n)"
  if (( nofile < 32768 )); then
    ulimit -n 65536 2>/dev/null || echo "[warn] 当前 ulimit -n=${nofile}，跑 1w 连接前请先执行 ulimit -n 65536"
  fi

  echo ""
  echo "============================================================"
  echo "执行用例: ${run_id}"
  echo "产物目录: ${out_dir}"
  echo "============================================================"

  snapshot_prometheus "${out_dir}" "before"
  start_sys_sampler "${out_dir}/sys-sample.log"
  local sampler_pid="${SAMPLER_PID}"
  trap 'kill "${sampler_pid}" 2>/dev/null || true' RETURN

  local exit_code=0
  "${LOADGEN_BIN}" "${args[@]}" | tee "${out_dir}/loadgen.log" || exit_code=$?

  snapshot_prometheus "${out_dir}" "after"
  kill "${sampler_pid}" 2>/dev/null || true
  trap - RETURN

  if [[ -f "${out_dir}/summary.json" ]]; then
    verify_mongo_conservation "${out_dir}/summary.json" "${out_dir}/mongo-conservation.txt"
  fi

  echo "用例 ${run_id} 结束，exit_code=${exit_code}，产物见 ${out_dir}"
  return "${exit_code}"
}

build_loadgen

if [[ "${SUITE}" == "all" ]]; then
  run_one_case T0
  run_one_case T1
  run_one_case T2
  run_one_case T3
else
  run_one_case "${SUITE}"
fi
