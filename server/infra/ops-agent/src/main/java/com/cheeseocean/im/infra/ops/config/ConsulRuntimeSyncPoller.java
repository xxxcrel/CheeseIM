package com.cheeseocean.im.infra.ops.config;

import com.cheeseocean.im.common.api.enums.OpsModuleEnum;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.ops.dto.OpsFilterSnapshotDTO;
import com.cheeseocean.im.infra.ops.OpsAgentProperties;
import com.cheeseocean.im.infra.ops.filter.ContentFilterEngine;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 集群模式 Consul KV Blocking Query 同步器（基于带连接池与长读超时的 Spring {@link RestClient}）。
 *
 * <p>节点启动时立即拉取一次当前配置与过滤规则快照，随后通过 {@code index + wait=30s}
 * 长轮询收敛新版本；Consul 不可用时静默退避并保持静态 YAML / 本地既有值，对业务零传导。</p>
 *
 * @author xxxcrel
 */
public class ConsulRuntimeSyncPoller {

    private static final Logger log = CommonLoggers.OPS;
    private static final long ERROR_BACKOFF_MS = 5_000L;
    private static final String CONSUL_KV_PATH_PREFIX = "/v1/kv/";

    private final OpsAgentProperties properties;
    private final NodeIdentityProvider identityProvider;
    private final RuntimeTunableRegistry configRegistry;
    private final ContentFilterEngine filterEngine;
    private final ObjectMapper objectMapper;
    private final RestClient blockingRestClient;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ExecutorService executor;

    public ConsulRuntimeSyncPoller(
            OpsAgentProperties properties,
            NodeIdentityProvider identityProvider,
            RuntimeTunableRegistry configRegistry,
            ContentFilterEngine filterEngine,
            ObjectMapper objectMapper) {
        this.properties = properties;
        this.identityProvider = identityProvider;
        this.configRegistry = configRegistry;
        this.filterEngine = filterEngine;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        HttpClient pooledClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(pooledClient);
        factory.setReadTimeout(Duration.ofSeconds(40));
        this.blockingRestClient = RestClient.builder()
                .requestFactory(factory)
                .build();
    }

    @PostConstruct
    public void start() {
        OpsModuleEnum module = identityProvider.getIdentity().module();
        if (!properties.isConsulRegisterEnabled()
                || module == OpsModuleEnum.ALL_IN_ONE
                || properties.getConsulUrl() == null
                || properties.getConsulUrl().isBlank()) {
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        boolean watchFilter = module == OpsModuleEnum.POSTOFFICE || module == OpsModuleEnum.POSTMASTER;
        int threads = watchFilter ? 2 : 1;
        this.executor = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "ops-consul-kv-watch");
            t.setDaemon(true);
            return t;
        });
        String runtimeKvPath = OpsConstants.CONSUL_KV_RUNTIME_PREFIX
                + module.getModuleKey()
                + OpsConstants.CONSUL_KV_CURRENT_SUFFIX;
        this.executor.submit(() -> watchLoop(runtimeKvPath, this::applyRuntimeConfigJson));
        if (watchFilter && filterEngine != null) {
            this.executor.submit(() -> watchLoop(OpsConstants.CONSUL_KV_FILTER_CURRENT, this::applyFilterSnapshotJson));
        }
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private void watchLoop(String kvPath, Consumer<String> consumer) {
        String baseUrl = properties.getConsulUrl().replaceAll("/+$", "");
        long lastIndex = 0L;
        while (running.get()) {
            try {
                String url = baseUrl + CONSUL_KV_PATH_PREFIX + kvPath + "?raw=true"
                        + (lastIndex > 0L ? "&index=" + lastIndex + "&wait=30s" : "");
                ResponseEntity<String> resp = blockingRestClient.get()
                        .uri(url)
                        .exchange((request, response) -> {
                            String body = response.bodyTo(String.class);
                            return ResponseEntity.status(response.getStatusCode())
                                    .headers(response.getHeaders())
                                    .body(body);
                        });
                if (resp == null) {
                    sleepQuietly(ERROR_BACKOFF_MS);
                    continue;
                }
                String indexHeader = resp.getHeaders().getFirst(OpsConstants.CONSUL_INDEX_HEADER);
                long nextIndex = indexHeader == null ? lastIndex : parseLongSafe(indexHeader);
                if (resp.getStatusCode().is2xxSuccessful() && resp.getBody() != null && !resp.getBody().isBlank()) {
                    if (nextIndex == 0L || nextIndex != lastIndex) {
                        consumer.accept(resp.getBody());
                    }
                    lastIndex = Math.max(lastIndex, nextIndex);
                } else if (resp.getStatusCode().value() == HttpStatus.NOT_FOUND.value()) {
                    lastIndex = Math.max(lastIndex, nextIndex);
                    sleepQuietly(ERROR_BACKOFF_MS);
                } else {
                    sleepQuietly(ERROR_BACKOFF_MS);
                }
            } catch (Exception ex) {
                log.debug("event=consul_kv_watch_failed kvPath={} exception={}",
                        kvPath, SafeLogSanitizer.exceptionSummary(ex));
                sleepQuietly(ERROR_BACKOFF_MS);
            }
        }
    }

    void applyRuntimeConfigJson(String body) {
        if (configRegistry == null) {
            return;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            long version = root.path("version").asLong(0L);
            if (version <= 0L || version <= configRegistry.activeVersion()) {
                return;
            }
            JsonNode valuesNode = root.get("values");
            if (valuesNode == null || !valuesNode.isObject()) {
                return;
            }
            Map<String, Object> values = objectMapper.convertValue(valuesNode, new TypeReference<>() {
            });
            configRegistry.apply(version, values);
        } catch (Exception ex) {
            log.warn("event=consul_runtime_config_apply_failed exception={}",
                    SafeLogSanitizer.exceptionSummary(ex));
        }
    }

    void applyFilterSnapshotJson(String body) {
        if (filterEngine == null) {
            return;
        }
        try {
            OpsFilterSnapshotDTO snapshot = objectMapper.readValue(body, OpsFilterSnapshotDTO.class);
            if (snapshot == null || snapshot.getVersion() <= filterEngine.activeVersion()) {
                return;
            }
            filterEngine.reload(snapshot);
        } catch (Exception ex) {
            log.warn("event=consul_filter_snapshot_apply_failed exception={}",
                    SafeLogSanitizer.exceptionSummary(ex));
        }
    }

    private long parseLongSafe(String raw) {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
