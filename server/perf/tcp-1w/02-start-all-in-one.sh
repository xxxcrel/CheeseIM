#!/usr/bin/env bash
# 启动 / 停止 / 构建 bootstrap-all（模式 A：单 JVM 基准）。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=common.env
source "${SCRIPT_DIR}/common.env"

ACTION="${1:-start}"
PID_DIR="${RUNTIME_DIR}/all-in-one"
LOG_FILE="${PID_DIR}/bootstrap-all.log"
PID_FILE="${PID_DIR}/bootstrap-all.pid"

build_jar() {
  echo "=== 构建 bootstrap-all bootJar ==="
  (cd "${SERVER_DIR}" && ./gradlew :bootstrap-all:bootJar)
}

stop_service() {
  if [[ -f "${PID_FILE}" ]]; then
    local pid
    pid="$(cat "${PID_FILE}")"
    if kill -0 "${pid}" 2>/dev/null; then
      echo "停止 bootstrap-all (pid=${pid})..."
      kill "${pid}" || true
      for _ in $(seq 1 30); do
        kill -0 "${pid}" 2>/dev/null || break
        sleep 1
      done
      kill -0 "${pid}" 2>/dev/null && kill -9 "${pid}" || true
    fi
    rm -f "${PID_FILE}"
  else
    echo "bootstrap-all 未运行"
  fi
}

status_service() {
  if [[ -f "${PID_FILE}" ]] && kill -0 "$(cat "${PID_FILE}")" 2>/dev/null; then
    local pid
    pid="$(cat "${PID_FILE}")"
    echo "bootstrap-all RUNNING (pid=${pid})"
    ps -p "${pid}" -o pid,pcpu,pmem,rss,vsz,etime,comm
    curl -fsS http://127.0.0.1:19079/actuator/health/readiness || true
    echo ""
  else
    echo "bootstrap-all STOPPED"
    return 1
  fi
}

start_service() {
  mkdir -p "${PID_DIR}"
  if [[ -f "${PID_FILE}" ]] && kill -0 "$(cat "${PID_FILE}")" 2>/dev/null; then
    echo "bootstrap-all 已在运行 (pid=$(cat "${PID_FILE}"))"
    return 0
  fi

  local nofile
  nofile="$(ulimit -n)"
  if [[ "${nofile}" != "unlimited" ]] && (( nofile < 32768 )); then
    ulimit -n 65536 2>/dev/null || ulimit -n 32768 2>/dev/null || echo "[warn] 当前 ulimit -n=${nofile}，建议先在终端执行 ulimit -n 65536"
  fi

  local jar
  if ! jar="$(find_boot_jar "runtime/bootstrap-all")"; then
    build_jar
    jar="$(find_boot_jar "runtime/bootstrap-all")"
  fi

  local java_bin
  java_bin="$(resolve_java25)" || {
    echo "[error] 未找到 JDK 25，请先设置 JAVA25_HOME 或执行 ./gradlew compileJava" >&2
    exit 1
  }

  export CHEESEIM_QUEUE_DATA_DIR="${PID_DIR}/chronicle-queue"
  mkdir -p "${CHEESEIM_QUEUE_DATA_DIR}"

  local app_args=(
    --cheeseim.queue.data-dir="${CHEESEIM_QUEUE_DATA_DIR}"
    --cheeseim.storage.type="${CHEESEIM_STORAGE_TYPE}"
    --cheeseim.storage.business.type="${CHEESEIM_BUSINESS_STORAGE_TYPE}"
    --cheeseim.storage.history.type="${CHEESEIM_HISTORY_STORAGE_TYPE}"
    --spring.data.redis.host="${SPRING_DATA_REDIS_HOST}"
    --spring.data.redis.port="${SPRING_DATA_REDIS_PORT}"
    --cheeseim.postoffice.websocket.enabled="${CHEESEIM_POSTOFFICE_WEBSOCKET_ENABLED}"
  )
  if [[ "${CHEESEIM_STORAGE_TYPE}" == "postgres" || "${CHEESEIM_BUSINESS_STORAGE_TYPE}" == "postgres" || "${CHEESEIM_HISTORY_STORAGE_TYPE}" == "postgres" ]]; then
    app_args+=(
      --cheeseim.storage.postgres.url="${CHEESEIM_POSTGRES_URL}"
      --cheeseim.storage.postgres.username="${CHEESEIM_POSTGRES_USERNAME}"
      --cheeseim.storage.postgres.password="${CHEESEIM_POSTGRES_PASSWORD}"
      --cheeseim.storage.postgres.maximum-pool-size="${CHEESEIM_POSTGRES_MAX_POOL_SIZE}"
      --cheeseim.storage.postgres.minimum-idle="${CHEESEIM_POSTGRES_MIN_IDLE}"
      --cheeseim.storage.postgres.schema-init-enabled="${CHEESEIM_POSTGRES_SCHEMA_INIT_ENABLED}"
    )
  fi
  if [[ "${CHEESEIM_STORAGE_TYPE}" == "mongo" || "${CHEESEIM_BUSINESS_STORAGE_TYPE}" == "mongo" || "${CHEESEIM_HISTORY_STORAGE_TYPE}" == "mongo" ]]; then
    export SPRING_MONGODB_URI="${MONGODB_URI}"
    app_args+=(--spring.mongodb.uri="${MONGODB_URI}")
  fi

  local jvm_heap="${ALL_IN_ONE_HEAP:--Xms2g -Xmx3g}"
  local jvm_direct="${ALL_IN_ONE_DIRECT:--XX:MaxDirectMemorySize=1g}"

  echo "=== 启动 bootstrap-all (storage=${CHEESEIM_STORAGE_TYPE}, TCP :5148, mgmt :19079) ==="
  echo "JAR : ${jar}"
  echo "LOG : ${LOG_FILE}"

  local launcher=()
  if command -v setsid >/dev/null 2>&1; then
    launcher=(setsid)
  else
    launcher=(nohup)
  fi

  # shellcheck disable=SC2086
  "${launcher[@]}" "${java_bin}" \
    ${jvm_heap} ${jvm_direct} \
    -XX:+UseG1GC -XX:MaxGCPauseMillis=50 \
    -Dchronicle.analytics.disable=true \
    --enable-native-access=ALL-UNNAMED \
    --sun-misc-unsafe-memory-access=allow \
    --add-exports=java.base/jdk.internal.ref=ALL-UNNAMED \
    --add-exports=java.base/sun.nio.ch=ALL-UNNAMED \
    --add-exports=jdk.unsupported/sun.misc=ALL-UNNAMED \
    --add-exports=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED \
    --add-opens=jdk.compiler/com.sun.tools.javac=ALL-UNNAMED \
    --add-opens=java.base/java.lang=ALL-UNNAMED \
    --add-opens=java.base/java.lang.reflect=ALL-UNNAMED \
    --add-opens=java.base/java.io=ALL-UNNAMED \
    --add-opens=java.base/java.util=ALL-UNNAMED \
    --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
    --add-opens=java.base/java.math=ALL-UNNAMED \
    -jar "${jar}" \
    "${app_args[@]}" \
    </dev/null > "${LOG_FILE}" 2>&1 &

  echo $! > "${PID_FILE}"
  wait_for_readiness "bootstrap-all" 19079 90
}

case "${ACTION}" in
  build) build_jar ;;
  start) start_service ;;
  stop) stop_service ;;
  restart) stop_service; start_service ;;
  status) status_service ;;
  *)
    echo "用法: $0 {build|start|stop|restart|status}" >&2
    exit 2
    ;;
esac
