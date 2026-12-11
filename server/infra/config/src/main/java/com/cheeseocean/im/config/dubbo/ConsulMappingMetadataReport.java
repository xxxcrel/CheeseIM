package com.cheeseocean.im.config.dubbo;

import com.ecwid.consul.v1.ConsulClient;
import com.ecwid.consul.v1.Response;
import com.ecwid.consul.v1.kv.model.GetValue;
import com.ecwid.consul.v1.kv.model.PutParams;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.config.configcenter.ConfigItem;
import org.apache.dubbo.metadata.MappingChangedEvent;
import org.apache.dubbo.metadata.MappingListener;
import org.apache.dubbo.metadata.ServiceNameMapping;
import org.apache.dubbo.metadata.store.consul.ConsulMetadataReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 补齐 Consul 元数据中心的服务接口到应用名映射（ServiceAppMapping）能力。
 *
 * <p>官方 {@link ConsulMetadataReport} 未覆写 {@code registerServiceAppMapping} 与
 * {@code getServiceAppMapping}，导致 Dubbo 3 应用级服务发现（{@code register-mode=instance}）
 * 无法在 Consul 下完成消费端接口到应用名的解析。本实现复用 Consul KV 与 CAS（{@code ModifyIndex}）
 * 语义完成并发安全的映射写入与周期监听。</p>
 *
 * @author xxxcrel
 */
public class ConsulMappingMetadataReport extends ConsulMetadataReport {

    private static final Logger log = LoggerFactory.getLogger(ConsulMappingMetadataReport.class);
    private static final String DEFAULT_MAPPING_GROUP = ServiceNameMapping.DEFAULT_MAPPING_GROUP;
    private static final int DEFAULT_CONSUL_PORT = 8500;
    private static final long DEFAULT_POLL_INTERVAL_SECONDS = 5L;

    private final ConsulClient mappingClient;
    private final String aclToken;
    private final String rootGroup;
    private final Map<String, Set<MappingListener>> listeners = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> lastObservedApps = new ConcurrentHashMap<>();
    private final ScheduledExecutorService poller;

    public ConsulMappingMetadataReport(URL url) {
        super(url);
        String host = url.getHost();
        int port = url.getPort() > 0 ? url.getPort() : DEFAULT_CONSUL_PORT;
        this.mappingClient = new ConsulClient(host, port);
        this.aclToken = url.getParameter("token");
        this.rootGroup = url.getParameter("group", "dubbo");
        long pollIntervalSeconds = Math.max(1L, url.getParameter("mapping-poll-interval-seconds", DEFAULT_POLL_INTERVAL_SECONDS));
        this.poller = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "dubbo-consul-mapping-poller");
            thread.setDaemon(true);
            return thread;
        });
        this.poller.scheduleWithFixedDelay(this::pollMappingsSafely, pollIntervalSeconds, pollIntervalSeconds, TimeUnit.SECONDS);
    }

    @Override
    public ConfigItem getConfigItem(String key, String group) {
        String kvKey = buildMappingKey(group, key);
        Response<GetValue> response = getKv(kvKey);
        GetValue value = response == null ? null : response.getValue();
        if (value == null) {
            return new ConfigItem(null, 0L);
        }
        return new ConfigItem(value.getDecodedValue(StandardCharsets.UTF_8), value.getModifyIndex());
    }

    @Override
    public boolean registerServiceAppMapping(String key, String group, String content, Object ticket) {
        String kvKey = buildMappingKey(group, key);
        PutParams params = new PutParams();
        long cas = ticket instanceof Number number ? number.longValue() : 0L;
        params.setCas(cas);
        Response<Boolean> response = aclToken == null || aclToken.isBlank()
                ? mappingClient.setKVValue(kvKey, content, params)
                : mappingClient.setKVValue(kvKey, content, aclToken, params);
        return response != null && Boolean.TRUE.equals(response.getValue());
    }

    @Override
    public Set<String> getServiceAppMapping(String serviceKey, URL url) {
        String kvKey = buildMappingKey(DEFAULT_MAPPING_GROUP, serviceKey);
        Response<GetValue> response = getKv(kvKey);
        GetValue value = response == null ? null : response.getValue();
        if (value == null) {
            return Collections.emptySet();
        }
        return parseAppNames(value.getDecodedValue(StandardCharsets.UTF_8));
    }

    @Override
    public Set<String> getServiceAppMapping(String serviceKey, MappingListener listener, URL url) {
        Set<String> apps = getServiceAppMapping(serviceKey, url);
        if (listener != null) {
            listeners.computeIfAbsent(serviceKey, ignored -> new CopyOnWriteArraySet<>()).add(listener);
            lastObservedApps.put(serviceKey, apps);
        }
        return apps;
    }

    @Override
    public void removeServiceAppMappingListener(String serviceKey, MappingListener listener) {
        Set<MappingListener> registered = listeners.get(serviceKey);
        if (registered == null) {
            return;
        }
        registered.remove(listener);
        if (registered.isEmpty()) {
            listeners.remove(serviceKey);
            lastObservedApps.remove(serviceKey);
        }
    }

    @Override
    public void destroy() {
        poller.shutdownNow();
        listeners.clear();
        lastObservedApps.clear();
        super.destroy();
    }

    private void pollMappingsSafely() {
        for (Map.Entry<String, Set<MappingListener>> entry : listeners.entrySet()) {
            String serviceKey = entry.getKey();
            Set<MappingListener> registered = entry.getValue();
            if (registered.isEmpty()) {
                continue;
            }
            try {
                Set<String> current = getServiceAppMapping(serviceKey, null);
                Set<String> previous = lastObservedApps.getOrDefault(serviceKey, Collections.emptySet());
                if (!current.equals(previous)) {
                    lastObservedApps.put(serviceKey, current);
                    MappingChangedEvent event = new MappingChangedEvent(serviceKey, current);
                    for (MappingListener listener : registered) {
                        listener.onEvent(event);
                    }
                }
            } catch (Exception ex) {
                log.debug("Consul service mapping poll failed for {}", serviceKey, ex);
            }
        }
    }

    private Response<GetValue> getKv(String kvKey) {
        return aclToken == null || aclToken.isBlank()
                ? mappingClient.getKVValue(kvKey)
                : mappingClient.getKVValue(kvKey, aclToken);
    }

    private String buildMappingKey(String group, String serviceKey) {
        String effectiveGroup = (group == null || group.isBlank()) ? DEFAULT_MAPPING_GROUP : group;
        return rootGroup + "/" + effectiveGroup + "/" + serviceKey;
    }

    private Set<String> parseAppNames(String content) {
        if (content == null || content.isBlank()) {
            return Collections.emptySet();
        }
        Set<String> apps = new LinkedHashSet<>();
        for (String part : content.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                apps.add(trimmed);
            }
        }
        return apps.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(apps);
    }
}
