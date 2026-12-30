#!/usr/bin/env bash
# WSL2 1w TCP 压测系统参数调优与环境体检脚本。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=common.env
source "${SCRIPT_DIR}/common.env"

APPLY_SYSCTL=true
if [[ "${1:-}" == "--check-only" ]]; then
  APPLY_SYSCTL=false
fi

if [[ "${APPLY_SYSCTL}" == "true" ]]; then
  echo "=== 应用 WSL 内核 TCP 调优参数 ==="
  sudo sysctl -e -w \
    net.core.somaxconn=32768 \
    net.ipv4.tcp_max_syn_backlog=32768 \
    net.core.netdev_max_backlog=32768 \
    net.ipv4.ip_local_port_range="10240 65000" \
    net.ipv4.tcp_tw_reuse=1
fi

echo ""
echo "=== 当前 WSL 硬件与内核状态 ==="
echo "CPU cores : $(nproc)"
free -h
echo "ulimit -n : $(ulimit -n)  (压测服务端与压测器所在终端均需先执行: ulimit -n 65536)"
sysctl -e net.core.somaxconn net.ipv4.tcp_max_syn_backlog net.core.netdev_max_backlog net.ipv4.ip_local_port_range net.ipv4.tcp_tw_reuse

echo ""
echo "=== 运行时依赖检查 ==="
if JAVA25_BIN="$(resolve_java25)"; then
  echo "JDK 25    : ${JAVA25_BIN}"
else
  echo "JDK 25    : 未找到（请设置 JAVA25_HOME 或先执行 cd server && ./gradlew compileJava 让 Gradle 自动下载 JDK 25）"
fi
echo "Go        : $(go version 2>/dev/null || echo '未安装')"
echo "psql      : $(command -v psql || echo '未安装（可选，用于 PostgreSQL 守恒自动核对）')"
echo "redis-cli : $(command -v redis-cli || echo '未安装（可选）')"

echo ""
echo "=== 中间件端口探测 ==="
check_port() {
  local label="$1" host="$2" port="$3"
  if timeout 1 bash -c "exec 3<>/dev/tcp/${host}/${port}" 2>/dev/null; then
    echo "  [OK]   ${label} (${host}:${port})"
  else
    echo "  [DOWN] ${label} (${host}:${port})"
  fi
}
check_port "PostgreSQL (两种模式必需)" "127.0.0.1" "5432"
check_port "Redis   (两种模式必需)" "${SPRING_DATA_REDIS_HOST}" "${SPRING_DATA_REDIS_PORT}"
check_port "Consul  (仅微服务必需)" "${CONSUL_SERVER_ADDR%:*}" "${CONSUL_SERVER_ADDR##*:}"
check_port "Kafka   (仅微服务必需)" "${KAFKA_BOOTSTRAP_SERVERS%:*}" "${KAFKA_BOOTSTRAP_SERVERS##*:}"
