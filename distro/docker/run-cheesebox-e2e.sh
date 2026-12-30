#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
COMPOSE_FILE="${SCRIPT_DIR}/docker-compose.e2e.yml"
SERVER_LOG="${TMPDIR:-/tmp}/cheeseim-e2e-server.log"

export CHEESEIM_STORAGE_TYPE="${CHEESEIM_STORAGE_TYPE:-postgres}"
export CHEESEIM_POSTGRES_URL="${CHEESEIM_POSTGRES_URL:-jdbc:postgresql://127.0.0.1:5432/cheese_im}"
export CHEESEIM_POSTGRES_USERNAME="${CHEESEIM_POSTGRES_USERNAME:-cheeseim}"
export CHEESEIM_POSTGRES_PASSWORD="${CHEESEIM_POSTGRES_PASSWORD:-cheeseim}"
export CHEESEIM_AUTH_JWT_SECRET="${CHEESEIM_AUTH_JWT_SECRET:-local-jwt-secret-at-least-32-bytes}"
export CHEESEIM_LOGIN_ASSERTION_ENABLED=true
export CHEESEIM_LOGIN_ASSERTION_SECRET="${CHEESEIM_LOGIN_ASSERTION_SECRET:-local-integration-secret-at-least-32-bytes}"

server_pid=""
cleanup() {
  if [[ -n "${server_pid}" ]]; then
    kill "${server_pid}" 2>/dev/null || true
    wait "${server_pid}" 2>/dev/null || true
  fi
  if [[ "${CHEESEIM_E2E_KEEP_MIDDLEWARE:-0}" != "1" ]]; then
    docker compose -f "${COMPOSE_FILE}" down >/dev/null
  fi
}
trap cleanup EXIT INT TERM

command -v docker >/dev/null || {
  echo "docker is required to run the CheeseBox E2E environment" >&2
  exit 1
}
command -v go >/dev/null || {
  echo "Go 1.26.0 or newer is required to run the CheeseBox E2E test" >&2
  exit 1
}

docker compose -f "${COMPOSE_FILE}" up -d --wait

(
  cd "${REPO_ROOT}/server"
  ./gradlew :bootstrap-all:bootRun \
    --args='--server.port=18079 --spring.application.name=cheese-im-all-in-one'
) >"${SERVER_LOG}" 2>&1 &
server_pid=$!

for _ in $(seq 1 60); do
  if curl --silent --output /dev/null http://127.0.0.1:18079/api/auth/login; then
    break
  fi
  if ! kill -0 "${server_pid}" 2>/dev/null; then
    echo "CheeseIM server exited before becoming healthy; log follows:" >&2
    tail -n 200 "${SERVER_LOG}" >&2
    exit 1
  fi
  sleep 1
done
curl --silent --output /dev/null http://127.0.0.1:18079/api/auth/login || {
  echo "CheeseIM HTTP API did not become ready; log follows:" >&2
  tail -n 200 "${SERVER_LOG}" >&2
  exit 1
}

cd "${REPO_ROOT}/sdks/go"
CHEESEIM_E2E=1 go test ./integration -v -count=1
