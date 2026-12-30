#!/usr/bin/env bash
# 基于 Spring Boot 4 jarmode=tools extract + JDK 25 原生 AOT Cache（JEP 483/514/515）
# 为指定 CheeseIM 服务生成解压布局（app.jar + lib/）与离线训练缓存 app.aot。
#
# 用法：
#   server/scripts/aot-cache.sh <module> [output-dir]
# 环境变量：
#   JAVA_BIN       指定 JDK 25 java 可执行文件路径（默认自动探测 JAVA25_HOME / JAVA_HOME / ~/.jdks / PATH）
#   AOT_JVM_OPTS   与运行期保持一致的 JVM 参数（默认 "-XX:+UseCompactObjectHeaders"）
#   AOT_EXTRA_ARGS 附加给训练进程的 Spring 参数

set -euo pipefail

if [[ $# -lt 1 ]]; then
    echo "Usage: $0 <module> [output-dir]" >&2
    echo "Supported modules: postdesk postbook postdepot postoffice postman postmaster bootstrap-all" >&2
    exit 64
fi

MODULE="$1"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SERVER_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
OUT_DIR="${2:-${SERVER_DIR}/build/aot/${MODULE}}"

case "${MODULE}" in
    postdesk|postbook|postdepot|postoffice|postman|postmaster)
        MODULE_DIR="${SERVER_DIR}/services/${MODULE}"
        ;;
    bootstrap-all)
        MODULE_DIR="${SERVER_DIR}/runtime/${MODULE}"
        ;;
    *)
        echo "Unsupported module: ${MODULE}" >&2
        exit 64
        ;;
esac

resolve_java25() {
    if [[ -n "${JAVA_BIN:-}" && -x "${JAVA_BIN}" ]]; then
        echo "${JAVA_BIN}"
        return 0
    fi
    local candidates=()
    [[ -n "${JAVA25_HOME:-}" ]] && candidates+=("${JAVA25_HOME}/bin/java")
    [[ -n "${JAVA_HOME:-}" ]] && candidates+=("${JAVA_HOME}/bin/java")
    local dir
    for dir in "${HOME}/.jdks"/* "${HOME}/.gradle/jdks"/*; do
        [[ -x "${dir}/bin/java" ]] && candidates+=("${dir}/bin/java")
    done
    command -v java >/dev/null 2>&1 && candidates+=("$(command -v java)")

    local bin
    for bin in "${candidates[@]}"; do
        if [[ -x "${bin}" ]] && "${bin}" -version 2>&1 | grep -Eq 'version "25[."]'; then
            echo "${bin}"
            return 0
        fi
    done
    echo "JDK 25 not found; set JAVA25_HOME or JAVA_BIN" >&2
    exit 1
}

JAVA="$(resolve_java25)"
BOOT_JAR="$(find "${MODULE_DIR}/build/libs" -maxdepth 1 -type f \
    -name "${MODULE}-*.jar" ! -name '*-plain.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' \
    | head -n 1)"

if [[ -z "${BOOT_JAR}" || ! -s "${BOOT_JAR}" ]]; then
    echo "Missing bootJar for ${MODULE}. Build it first: (cd server && ./gradlew :${MODULE}:bootJar)" >&2
    exit 1
fi

rm -rf "${OUT_DIR}"
mkdir -p "${OUT_DIR}"

echo "[aot-cache] Extracting ${BOOT_JAR} -> ${OUT_DIR}"
"${JAVA}" -Djarmode=tools -jar "${BOOT_JAR}" extract --destination "${OUT_DIR}"

EXTRACTED_JAR="${OUT_DIR}/$(basename "${BOOT_JAR}")"
if [[ ! -f "${EXTRACTED_JAR}" ]]; then
    EXTRACTED_JAR="$(find "${OUT_DIR}" -maxdepth 1 -type f -name '*.jar' | head -n 1)"
fi
# 统一命名为 app.jar，便于容器与启动脚本一致引用
if [[ "${EXTRACTED_JAR}" != "${OUT_DIR}/app.jar" ]]; then
    mv "${EXTRACTED_JAR}" "${OUT_DIR}/app.jar"
fi

TMP_QUEUE_DIR="${OUT_DIR}/.tmp-aot-queue"
mkdir -p "${TMP_QUEUE_DIR}"
cleanup() {
    rm -rf "${TMP_QUEUE_DIR}" "${OUT_DIR}/app.aot.config"
}
trap cleanup EXIT

AOT_JVM_OPTS="${AOT_JVM_OPTS:--XX:+UseCompactObjectHeaders}"
read -r -a JVM_EXTRA <<< "${AOT_JVM_OPTS}"
EXTRA_APP_ARGS=()
if [[ -n "${AOT_EXTRA_ARGS:-}" ]]; then
    read -r -a EXTRA_APP_ARGS <<< "${AOT_EXTRA_ARGS}"
fi

echo "[aot-cache] Training JDK 25 AOT Cache for ${MODULE} -> ${OUT_DIR}/app.aot"
(
    cd "${OUT_DIR}"
    CHEESEIM_TOKEN_SECRET="${CHEESEIM_TOKEN_SECRET:-aot-training-placeholder-secret-at-least-32-bytes}" \
    CHEESEIM_SERVER_API_SECRET="${CHEESEIM_SERVER_API_SECRET:-aot-training-server-secret-at-least-32-bytes}" \
    CHEESEIM_MEDIA_ATTACHMENT_TOKEN_SECRET="${CHEESEIM_MEDIA_ATTACHMENT_TOKEN_SECRET:-aot-training-media-secret-at-least-32-bytes}" \
    "${JAVA}" \
        "${JVM_EXTRA[@]}" \
        -XX:AOTCacheOutput="${OUT_DIR}/app.aot" \
        -Dspring.context.exit=onRefresh \
        -Dchronicle.analytics.disable=true \
        --enable-native-access=ALL-UNNAMED \
        --sun-misc-unsafe-memory-access=allow \
        --add-exports=java.base/jdk.internal.ref=ALL-UNNAMED \
        --add-exports=java.base/sun.nio.ch=ALL-UNNAMED \
        --add-exports=jdk.unsupported/sun.misc=ALL-UNNAMED \
        --add-opens=java.base/java.lang=ALL-UNNAMED \
        --add-opens=java.base/java.lang.reflect=ALL-UNNAMED \
        --add-opens=java.base/java.io=ALL-UNNAMED \
        --add-opens=java.base/java.nio.channels.spi=ALL-UNNAMED \
        --add-opens=java.base/java.util=ALL-UNNAMED \
        --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
        --add-opens=java.base/java.math=ALL-UNNAMED \
        -jar "${OUT_DIR}/app.jar" \
        --cheeseim.queue.type=chronicle \
        --cheeseim.queue.data-dir="${TMP_QUEUE_DIR}" \
        --cheeseim.storage.postgres.url="jdbc:postgresql://127.0.0.1:5432/cheese_im" \
        --cheeseim.storage.postgres.username=cheeseim \
        --cheeseim.storage.postgres.password=aot-training-placeholder \
        --cheeseim.storage.postgres.schema-init-enabled=false \
        --cheeseim.storage.postgres.minimum-idle=0 \
        --cheeseim.storage.postgres.initialization-fail-timeout=-1 \
        --cheeseim.object-storage.enabled=false \
        --cheeseim.postoffice.direct-push.enabled=false \
        --cheeseim.postoffice.tcp.enabled=false \
        --cheeseim.postoffice.websocket.enabled=false \
        --spring.data.redis.lettuce.pool.min-idle=0 \
        --dubbo.registry.address=N/A \
        --dubbo.registry.register=false \
        --dubbo.registry.subscribe=false \
        --dubbo.metadata-report.address= \
        --cheeseim.ops.agent.consul-register-enabled=false \
        --management.server.port=-1 \
        "${EXTRA_APP_ARGS[@]}"
)

ls -lh "${OUT_DIR}/app.aot"
echo "[aot-cache] Ready. Run with: ${JAVA} ${AOT_JVM_OPTS} -XX:AOTCache=${OUT_DIR}/app.aot -jar ${OUT_DIR}/app.jar"
