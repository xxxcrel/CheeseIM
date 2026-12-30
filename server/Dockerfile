# syntax=docker/dockerfile:1.7

FROM eclipse-temurin:25-jdk AS builder

ARG MODULE
WORKDIR /workspace

COPY . .

RUN case "${MODULE}" in \
        postdesk|postbook|postdepot|postoffice|postman|postmaster) ;; \
        *) echo "Unsupported production module: ${MODULE}" >&2; exit 64 ;; \
    esac \
    && chmod +x gradlew \
    && ./gradlew ":${MODULE}:bootJar" --no-daemon \
    && find "services/${MODULE}/build/libs" -maxdepth 1 -type f \
        -name '*.jar' ! -name '*-plain.jar' \
        -exec cp '{}' /workspace/app.jar ';' \
    && test -s /workspace/app.jar \
    && java -Djarmode=tools -jar /workspace/app.jar \
        extract --destination /workspace/extracted \
    && mv /workspace/extracted/app.jar /workspace/extracted/app.jar 2>/dev/null || true

FROM eclipse-temurin:25-jre

ARG MODULE
ARG VERSION=dev
ARG ENABLE_AOT_CACHE=true

LABEL org.opencontainers.image.title="CheeseIM ${MODULE}" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.source="https://github.com/cheeseocean/CheeseIM"

RUN groupadd --system --gid 10001 cheeseim \
    && useradd --system --uid 10001 --gid cheeseim --home-dir /app cheeseim \
    && mkdir -p /app/logs /app/data \
    && chown -R cheeseim:cheeseim /app

WORKDIR /app
COPY --from=builder --chown=cheeseim:cheeseim /workspace/extracted/lib/ ./lib/
COPY --from=builder --chown=cheeseim:cheeseim /workspace/extracted/app.jar ./app.jar

# 在与生产完全一致的 JRE 镜像与 JVM 标志下执行 JDK 25 原生 AOT Cache 离线训练（JEP 483/514/515）
RUN if [ "${ENABLE_AOT_CACHE}" = "true" ]; then \
        mkdir -p /tmp/aot-queue \
        && CHEESEIM_TOKEN_SECRET="aot-training-placeholder-secret-at-least-32-bytes" \
           CHEESEIM_SERVER_API_SECRET="aot-training-server-secret-at-least-32-bytes" \
           CHEESEIM_MEDIA_ATTACHMENT_TOKEN_SECRET="aot-training-media-secret-at-least-32-bytes" \
           java -XX:+UseCompactObjectHeaders \
                -XX:AOTCacheOutput=/app/app.aot \
                -Dspring.context.exit=onRefresh \
                --enable-native-access=ALL-UNNAMED \
                --sun-misc-unsafe-memory-access=allow \
                -jar /app/app.jar \
                --cheeseim.queue.type=chronicle \
                --cheeseim.queue.data-dir=/tmp/aot-queue \
                --cheeseim.storage.postgres.url=jdbc:postgresql://127.0.0.1:5432/cheese_im \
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
        && rm -rf /tmp/aot-queue /app/app.aot.config \
        && chown cheeseim:cheeseim /app/app.aot; \
    fi

USER 10001:10001

ENV SPRING_PROFILES_ACTIVE=cluster \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0 -XX:InitialRAMPercentage=25.0 -XX:+ExitOnOutOfMemoryError -XX:+UseCompactObjectHeaders --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow"

ENTRYPOINT ["sh", "-c", "if [ -f /app/app.aot ]; then exec java -XX:AOTCache=/app/app.aot -jar /app/app.jar \"$@\"; else exec java -jar /app/app.jar \"$@\"; fi", "--"]
