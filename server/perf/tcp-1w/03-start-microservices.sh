#!/usr/bin/env bash
# 启动 / 停止 / 构建微服务模式（模式 B：5 核心服务 + 可选 postdesk）。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=common.env
source "${SCRIPT_DIR}/common.env"

ACTION="${1:-start}"
WITH_POSTDESK="${WITH_POSTDESK:-${WITH_API_SERVER:-true}}"
PID_DIR="${RUNTIME_DIR}/microservices"

# 按依赖顺序编排：名称|模块目录|管理端口|JVM参数
SERVICES=(
  "postbook|services/postbook|19085|-Xms512m -Xmx1g"
  "postmaster|services/postmaster|19081|-Xms512m -Xmx1g"
  "postbox|services/postbox|19082|-Xms384m -Xmx768m"
  "postman|services/postman|19083|-Xms384m -Xmx768m"
  "postoffice|services/postoffice|19080|-Xms1g -Xmx1536m -XX:MaxDirectMemorySize=512m"
)
if [[ "${WITH_POSTDESK}" == "true" ]]; then
  SERVICES+=("postdesk|services/postdesk|19079|-Xms256m -Xmx512m")
fi

build_jars() {
  echo "=== 构建独立微服务 bootJar ==="
  (cd "${SERVER_DIR}" && ./gradlew :postbook:bootJar :postmaster:bootJar :postbox:bootJar :postman:bootJar :postoffice:bootJar :postdesk:bootJar :postdepot:bootJar)
}

stop_services() {
  local i entry name pid_file pid
  for (( i=${#SERVICES[@]}-1; i>=0; i-- )); do
    entry="${SERVICES[$i]}"
    IFS='|' read -r name _ _ _ <<< "${entry}"
    pid_file="${PID_DIR}/${name}.pid"
    if [[ -f "${pid_file}" ]]; then
      pid="$(cat "${pid_file}")"
      if kill -0 "${pid}" 2>/dev/null; then
        echo "停止 ${name} (pid=${pid})..."
        kill "${pid}" || true
        for _ in $(seq 1 20); do
          kill -0 "${pid}" 2>/dev/null || break
          sleep 1
        done
        kill -0 "${pid}" 2>/dev/null && kill -9 "${pid}" || true
      fi
      rm -f "${pid_file}"
    fi
  done
}

status_services() {
  local entry name mgmt_port pid_file pid state
  for entry in "${SERVICES[@]}"; do
    IFS='|' read -r name _ mgmt_port _ <<< "${entry}"
    pid_file="${PID_DIR}/${name}.pid"
    if [[ -f "${pid_file}" ]] && kill -0 "$(cat "${pid_file}")" 2>/dev/null; then
      pid="$(cat "${pid_file}")"
      state="$(curl -fsS --max-time 2 "http://127.0.0.1:${mgmt_port}/actuator/health/readiness" 2>/dev/null || echo 'UNREACHABLE')"
      printf "%-12s RUNNING pid=%-7s rss=%sKiB readiness=%s\n" \
        "${name}" "${pid}" "$(ps -p "${pid}" -o rss= | tr -d ' ')" "${state}"
    else
      printf "%-12s STOPPED\n" "${name}"
    fi
  done
}

start_services() {
  mkdir -p "${PID_DIR}"

  local nofile
  nofile="$(ulimit -n)"
  if (( nofile < 32768 )); then
    ulimit -n 65536 2>/dev/null || echo "[warn] 当前 ulimit -n=${nofile}，建议先在终端执行 ulimit -n 65536"
  fi

  local java_bin
  java_bin="$(resolve_java25)" || {
    echo "[error] 未找到 JDK 25，请先设置 JAVA25_HOME 或执行 ./gradlew compileJava" >&2
    exit 1
  }

  # 微服务 cluster profile 公共环境变量（关闭 2PC 事务 + 批提交，对齐 M05 实测基线）
  export CHEESEIM_QUEUE_TYPE="${CHEESEIM_QUEUE_TYPE:-kafka}"
  export KAFKA_TRANSACTIONAL_SEND="${KAFKA_TRANSACTIONAL_SEND:-false}"
  export KAFKA_SINGLE_CONSUMER_ACK_MODE="${KAFKA_SINGLE_CONSUMER_ACK_MODE:-BATCH}"
  export KAFKA_TOPICS_AUTO_CREATE_ENABLED="${KAFKA_TOPICS_AUTO_CREATE_ENABLED:-false}"
  export KAFKA_TOPIC_PARTITIONS="${KAFKA_TOPIC_PARTITIONS:-12}"
  export KAFKA_INGRESS_PARTITIONS="${KAFKA_INGRESS_PARTITIONS:-${KAFKA_TOPIC_PARTITIONS}}"
  export KAFKA_DELIVERY_PARTITIONS="${KAFKA_DELIVERY_PARTITIONS:-${KAFKA_TOPIC_PARTITIONS}}"
  export KAFKA_GROUP_FANOUT_PARTITIONS="${KAFKA_GROUP_FANOUT_PARTITIONS:-${KAFKA_TOPIC_PARTITIONS}}"
  export KAFKA_OFFLINE_PUSH_PARTITIONS="${KAFKA_OFFLINE_PUSH_PARTITIONS:-${KAFKA_TOPIC_PARTITIONS}}"
  export KAFKA_TOPIC_REPLICATION_FACTOR="${KAFKA_TOPIC_REPLICATION_FACTOR:-1}"
  export KAFKA_TOPIC_MIN_ISR="${KAFKA_TOPIC_MIN_ISR:-1}"
  export CHEESEIM_MONGO_TRANSACTIONS_ENABLED="${CHEESEIM_MONGO_TRANSACTIONS_ENABLED:-false}"
  export CHEESEIM_NODE_ID="${CHEESEIM_NODE_ID:-postoffice-1}"
  export CHEESEIM_POSTOFFICE_DIRECT_PUSH_ADVERTISE_HOST="${CHEESEIM_POSTOFFICE_DIRECT_PUSH_ADVERTISE_HOST:-127.0.0.1}"
  export CHEESEIM_DIRECT_PUSH_AUTH_TOKEN="${CHEESEIM_DIRECT_PUSH_AUTH_TOKEN:-cheeseim-perf-direct-push-token-32bytes}"

  local common_args=(
    --spring.profiles.active=cluster
    --cheeseim.storage.type="${CHEESEIM_STORAGE_TYPE}"
    --spring.data.redis.host="${SPRING_DATA_REDIS_HOST}"
    --spring.data.redis.port="${SPRING_DATA_REDIS_PORT}"
    --spring.data.redis.database="${SPRING_DATA_REDIS_DATABASE}"
    --cheeseim.postoffice.websocket.enabled="${CHEESEIM_POSTOFFICE_WEBSOCKET_ENABLED}"
  )
  if [[ -n "${SPRING_DATA_REDIS_PASSWORD}" ]]; then
    export REDIS_PASSWORD="${SPRING_DATA_REDIS_PASSWORD}"
    common_args+=(--spring.data.redis.password="${SPRING_DATA_REDIS_PASSWORD}")
  fi
  if [[ "${CHEESEIM_STORAGE_TYPE}" == "postgres" ]]; then
    common_args+=(
      --cheeseim.storage.postgres.url="${CHEESEIM_POSTGRES_URL}"
      --cheeseim.storage.postgres.username="${CHEESEIM_POSTGRES_USERNAME}"
      --cheeseim.storage.postgres.password="${CHEESEIM_POSTGRES_PASSWORD}"
      --cheeseim.storage.postgres.schema-init-enabled="${CHEESEIM_POSTGRES_SCHEMA_INIT_ENABLED}"
    )
    if [[ -n "${CHEESEIM_MICROSERVICES_POSTGRES_MAX_POOL_SIZE:-}" ]]; then
      common_args+=(--cheeseim.storage.postgres.maximum-pool-size="${CHEESEIM_MICROSERVICES_POSTGRES_MAX_POOL_SIZE}")
    fi
    if [[ -n "${CHEESEIM_MICROSERVICES_POSTGRES_MIN_IDLE:-}" ]]; then
      common_args+=(--cheeseim.storage.postgres.minimum-idle="${CHEESEIM_MICROSERVICES_POSTGRES_MIN_IDLE}")
    fi
  fi

  local entry name mod_dir mgmt_port jvm_opts jar pid_file log_file
  for entry in "${SERVICES[@]}"; do
    IFS='|' read -r name mod_dir mgmt_port jvm_opts <<< "${entry}"
    pid_file="${PID_DIR}/${name}.pid"
    log_file="${PID_DIR}/${name}.log"

    if [[ -f "${pid_file}" ]] && kill -0 "$(cat "${pid_file}")" 2>/dev/null; then
      echo "[skip] ${name} 已在运行 (pid=$(cat "${pid_file}"))"
      continue
    fi

    if ! jar="$(find_boot_jar "${mod_dir}")"; then
      build_jars
      jar="$(find_boot_jar "${mod_dir}")"
    fi

    echo "=== 启动 ${name} (mgmt :${mgmt_port}) ==="
    # shellcheck disable=SC2086
    setsid "${java_bin}" \
      ${jvm_opts} \
      -XX:+UseG1GC -XX:MaxGCPauseMillis=50 \
      -jar "${jar}" \
      "${common_args[@]}" \
      </dev/null > "${log_file}" 2>&1 &

    echo $! > "${pid_file}"
    wait_for_readiness "${name}" "${mgmt_port}" 120
  done
}

case "${ACTION}" in
  build) build_jars ;;
  start) start_services ;;
  stop) stop_services ;;
  restart) stop_services; start_services ;;
  status) status_services ;;
  *)
    echo "用法: $0 {build|start|stop|restart|status}" >&2
    exit 2
    ;;
esac
