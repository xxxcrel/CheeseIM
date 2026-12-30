package com.cheeseocean.im.infra.ops;

import com.cheeseocean.im.common.core.node.NodeIdentity;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.node.NodeLifecycleState;
import com.cheeseocean.im.common.core.ops.OpsConnectionSummaryProvider;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.ops.OpsDiagnosticsProvider;
import com.cheeseocean.im.common.core.queue.QueueListenerControl;
import com.cheeseocean.im.common.ops.dto.OpsConnectionSummaryDTO;
import com.cheeseocean.im.common.ops.dto.OpsFilterSnapshotDTO;
import com.cheeseocean.im.common.ops.dto.OpsFilterStatusDTO;
import com.cheeseocean.im.common.ops.dto.OpsLifecycleRequest;
import com.cheeseocean.im.common.ops.dto.OpsLifecycleResponse;
import com.cheeseocean.im.common.ops.dto.OpsListeningPortDTO;
import com.cheeseocean.im.common.ops.dto.OpsLogLevelRequest;
import com.cheeseocean.im.common.ops.dto.OpsLogLevelResponse;
import com.cheeseocean.im.common.ops.dto.OpsNodeInfoDTO;
import com.cheeseocean.im.common.ops.dto.OpsQueueListenerDTO;
import com.cheeseocean.im.common.ops.dto.OpsQueueListenerStateRequest;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigItemDTO;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigUpdateRequest;
import com.cheeseocean.im.infra.ops.config.RuntimeTunableRegistry;
import com.cheeseocean.im.infra.ops.filter.ContentFilterEngine;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.core.env.Environment;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code ops-agent} 协议无关核心服务，统一承载全部 {@code /ops/**} 管理操作，
 * 供非 Web 服务的 Netty 管理服务器与 Web 服务的管理上下文控制器共同委托调用。
 *
 * @author xxxcrel
 */
public class OpsAgentService {

    private static final int HTTP_BAD_REQUEST = 400;
    private static final int HTTP_NOT_FOUND = 404;
    private static final int HTTP_NOT_IMPLEMENTED = 501;

    private final NodeIdentityProvider identityProvider;
    private final OpsLogLevelManager logLevelManager;
    private final ObjectProvider<LifecycleController> lifecycleControllerProvider;
    private final ObjectProvider<QueueListenerControl> queueListenerControlProvider;
    private final ObjectProvider<ApplicationAvailability> availabilityProvider;
    private final ObjectProvider<OpsConnectionSummaryProvider> connectionSummaryProvider;
    private final ObjectProvider<RuntimeTunableRegistry> runtimeTunableRegistryProvider;
    private final ObjectProvider<ContentFilterEngine> contentFilterEngineProvider;
    private final ObjectProvider<OpsDiagnosticsProvider> diagnosticsProviders;
    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
    private final Environment environment;

    public OpsAgentService(
            NodeIdentityProvider identityProvider,
            OpsLogLevelManager logLevelManager,
            ObjectProvider<LifecycleController> lifecycleControllerProvider,
            ObjectProvider<QueueListenerControl> queueListenerControlProvider,
            ObjectProvider<ApplicationAvailability> availabilityProvider,
            ObjectProvider<OpsConnectionSummaryProvider> connectionSummaryProvider,
            ObjectProvider<RuntimeTunableRegistry> runtimeTunableRegistryProvider,
            ObjectProvider<ContentFilterEngine> contentFilterEngineProvider,
            ObjectProvider<OpsDiagnosticsProvider> diagnosticsProviders,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            Environment environment) {
        this.identityProvider = identityProvider;
        this.logLevelManager = logLevelManager;
        this.lifecycleControllerProvider = lifecycleControllerProvider;
        this.queueListenerControlProvider = queueListenerControlProvider;
        this.availabilityProvider = availabilityProvider;
        this.connectionSummaryProvider = connectionSummaryProvider;
        this.runtimeTunableRegistryProvider = runtimeTunableRegistryProvider;
        this.contentFilterEngineProvider = contentFilterEngineProvider;
        this.diagnosticsProviders = diagnosticsProviders;
        this.redisTemplateProvider = redisTemplateProvider;
        this.environment = environment;
    }

    public OpsNodeInfoDTO getNodeInfo() {
        NodeIdentity id = identityProvider.getIdentity();
        ApplicationAvailability availability = getIfAvailable(availabilityProvider);
        boolean readinessUp = availability == null
                || availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC;
        LifecycleController lc = getIfAvailable(lifecycleControllerProvider);
        NodeLifecycleState currentState = lc != null
                ? lc.getLifecycleState()
                : (readinessUp ? NodeLifecycleState.SERVING : NodeLifecycleState.STARTING);

        OpsNodeInfoDTO dto = new OpsNodeInfoDTO();
        dto.setNodeId(id.nodeId());
        dto.setModule(id.module().getModuleKey());
        dto.setApplicationName(id.module().getApplicationName());
        dto.setClusterId(id.clusterId());
        dto.setVersion(id.version());
        dto.setGitSha(id.gitSha());
        dto.setStartedAtMs(id.startedAtMs());
        dto.setLifecycleState(currentState.name());
        dto.setReadinessUp(readinessUp);
        RuntimeTunableRegistry configRegistry = getIfAvailable(runtimeTunableRegistryProvider);
        ContentFilterEngine filterEngine = getIfAvailable(contentFilterEngineProvider);
        dto.setRuntimeConfigVersion(configRegistry == null ? 0L : configRegistry.activeVersion());
        dto.setFilterRuleVersion(filterEngine == null ? 0L : filterEngine.activeVersion());
        dto.setActiveLogOverrides(logLevelManager.snapshotActiveOverrides());

        OpsConnectionSummaryProvider connProvider = getIfAvailable(connectionSummaryProvider);
        if (connProvider != null) {
            OpsConnectionSummaryProvider.ConnectionSummarySnapshot snap = connProvider.capture();
            dto.setActiveConnections(snap.totalConnections());
            dto.setOnlineUsers(snap.onlineUsers());
        }
        dto.setListeningPorts(collectListeningPorts(id.module().getModuleKey()));
        return dto;
    }

    public List<OpsListeningPortDTO> collectListeningPorts(String moduleKey) {
        List<OpsListeningPortDTO> ports = new ArrayList<>();
        if (environment == null) {
            return ports;
        }
        boolean isAll = "all".equals(moduleKey);

        int httpPort = readInt("server.port", -1);
        if (httpPort > 0) {
            String httpModule = isAll ? "postdesk" : moduleKey;
            String purpose = switch (httpModule) {
                case "postdesk" -> "HTTP API / 鉴权入口";
                default -> "HTTP 业务端口";
            };
            ports.add(new OpsListeningPortDTO(httpModule, httpPort, "HTTP", purpose));
        }

        if (isAll || "postoffice".equals(moduleKey)) {
            if (readBoolean("cheeseim.postoffice.websocket.enabled", true)) {
                int wsPort = readInt("cheeseim.postoffice.websocket.port", -1);
                if (wsPort > 0) {
                    ports.add(new OpsListeningPortDTO("postoffice", wsPort, "WS", "WebSocket 客户端网关"));
                }
            }
            if (readBoolean("cheeseim.postoffice.tcp.enabled", true)) {
                int tcpPort = readInt("cheeseim.postoffice.tcp.port", -1);
                if (tcpPort > 0) {
                    ports.add(new OpsListeningPortDTO("postoffice", tcpPort, "TCP", "TCP 长连接网关"));
                }
            }
            if (readBoolean("cheeseim.postoffice.direct-push.enabled", true)) {
                int pushPort = readInt("cheeseim.postoffice.direct-push.port", -1);
                if (pushPort > 0) {
                    ports.add(new OpsListeningPortDTO("postoffice", pushPort, "PUSH", "内网在线直推通道"));
                }
            }
        }

        int dubboPort = readInt("dubbo.protocol.port", -1);
        if (dubboPort > 0 && !isAll) {
            ports.add(new OpsListeningPortDTO(moduleKey, dubboPort, "DUBBO", "Dubbo RPC 服务端口"));
        }

        int mgmtPort = readInt("management.server.port", -1);
        if (mgmtPort > 0) {
            ports.add(new OpsListeningPortDTO(moduleKey, mgmtPort, "OPS", "Actuator / 运维管理端口"));
        }
        return ports;
    }

    public OpsLifecycleResponse updateLifecycle(OpsLifecycleRequest request, String operator) {
        if (request == null || request.getTargetState() == null || request.getTargetState().isBlank()) {
            throw new OpsAgentException(HTTP_BAD_REQUEST, "targetState is required");
        }
        if (!"DRAINING".equalsIgnoreCase(request.getTargetState())) {
            throw new OpsAgentException(HTTP_BAD_REQUEST, "Only targetState=DRAINING is supported");
        }
        if (request.getDeadlineSeconds() < 5 || request.getDeadlineSeconds() > 600) {
            throw new OpsAgentException(HTTP_BAD_REQUEST, "deadlineSeconds must be between 5 and 600");
        }
        LifecycleController lc = getIfAvailable(lifecycleControllerProvider);
        if (lc == null) {
            throw new OpsAgentException(HTTP_NOT_IMPLEMENTED, "LifecycleController not available");
        }
        String safeOperator = (operator == null || operator.isBlank()) ? "dev" : operator;
        NodeLifecycleState nextState = lc.triggerDrain(
                request.getDeadlineSeconds(), request.getReason(), safeOperator);
        ApplicationAvailability availability = getIfAvailable(availabilityProvider);
        boolean readinessUp = availability == null
                || availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC;

        OpsLifecycleResponse resp = new OpsLifecycleResponse();
        resp.setNodeId(identityProvider.getNodeId());
        resp.setLifecycleState(nextState.name());
        resp.setReadinessUp(readinessUp);
        resp.setDeadlineSeconds(request.getDeadlineSeconds());
        return resp;
    }

    public List<OpsQueueListenerDTO> listQueueListeners() {
        QueueListenerControl control = getIfAvailable(queueListenerControlProvider);
        if (control == null) {
            return List.of();
        }
        List<QueueListenerControl.ListenerSnapshot> snapshots = control.list();
        List<OpsQueueListenerDTO> out = new ArrayList<>(snapshots.size());
        for (QueueListenerControl.ListenerSnapshot snap : snapshots) {
            out.add(toListenerDto(snap));
        }
        return out;
    }

    public OpsQueueListenerDTO updateQueueListenerState(
            String listenerId,
            OpsQueueListenerStateRequest request) {
        if (request == null) {
            throw new OpsAgentException(HTTP_BAD_REQUEST, "request body is required");
        }
        QueueListenerControl control = getIfAvailable(queueListenerControlProvider);
        if (control == null) {
            throw new OpsAgentException(HTTP_NOT_IMPLEMENTED, "QueueListenerControl not available");
        }
        try {
            QueueListenerControl.ListenerSnapshot snapshot = request.isPaused()
                    ? control.pause(listenerId)
                    : control.resume(listenerId);
            return toListenerDto(snapshot);
        } catch (IllegalArgumentException ex) {
            throw new OpsAgentException(HTTP_NOT_FOUND, ex.getMessage(), ex);
        }
    }

    public OpsLogLevelResponse updateLogLevel(OpsLogLevelRequest request, String operator) {
        if (request == null) {
            throw new OpsAgentException(HTTP_BAD_REQUEST, "request body is required");
        }
        if (request.getLoggerName() == null || request.getLoggerName().isBlank()) {
            throw new OpsAgentException(HTTP_BAD_REQUEST, "loggerName is required");
        }
        if (request.getLevel() == null || request.getLevel().isBlank()) {
            throw new OpsAgentException(HTTP_BAD_REQUEST, "level is required");
        }
        if (request.getTtlSeconds() < 60 || request.getTtlSeconds() > 3600) {
            throw new OpsAgentException(HTTP_BAD_REQUEST, "ttlSeconds must be between 60 and 3600");
        }
        String safeOperator = (operator == null || operator.isBlank()) ? "dev" : operator;
        try {
            return logLevelManager.applyTemporaryLevel(
                    request.getLoggerName(),
                    request.getLevel(),
                    request.getTtlSeconds(),
                    safeOperator);
        } catch (IllegalArgumentException ex) {
            throw new OpsAgentException(HTTP_BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    public OpsConnectionSummaryDTO getConnectionSummary() {
        OpsConnectionSummaryDTO dto = new OpsConnectionSummaryDTO();
        dto.setNodeId(identityProvider.getNodeId());
        OpsConnectionSummaryProvider connProvider = getIfAvailable(connectionSummaryProvider);
        if (connProvider != null) {
            OpsConnectionSummaryProvider.ConnectionSummarySnapshot snap = connProvider.capture();
            dto.setTotalConnections(snap.totalConnections());
            dto.setOnlineUsers(snap.onlineUsers());
            dto.setByPlatform(snap.byPlatform());
            dto.setByTransport(snap.byTransport());
        }
        return dto;
    }

    public List<OpsRuntimeConfigItemDTO> getRuntimeConfig() {
        RuntimeTunableRegistry registry = getIfAvailable(runtimeTunableRegistryProvider);
        return registry == null ? List.of() : registry.listItems();
    }

    public List<OpsRuntimeConfigItemDTO> applyRuntimeConfig(OpsRuntimeConfigUpdateRequest request) {
        if (request == null) {
            throw new OpsAgentException(HTTP_BAD_REQUEST, "request body is required");
        }
        RuntimeTunableRegistry registry = getIfAvailable(runtimeTunableRegistryProvider);
        if (registry == null) {
            throw new OpsAgentException(HTTP_NOT_IMPLEMENTED, "RuntimeTunableRegistry not available");
        }
        try {
            return registry.apply(request.getVersion(), request.getValues());
        } catch (IllegalArgumentException ex) {
            throw new OpsAgentException(HTTP_BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    public OpsFilterStatusDTO getFilterStatus() {
        ContentFilterEngine engine = getIfAvailable(contentFilterEngineProvider);
        if (engine == null) {
            return new OpsFilterStatusDTO();
        }
        return engine.status();
    }

    public OpsFilterStatusDTO applyFilterSnapshot(OpsFilterSnapshotDTO snapshot) {
        if (snapshot == null) {
            throw new OpsAgentException(HTTP_BAD_REQUEST, "snapshot body is required");
        }
        ContentFilterEngine engine = getIfAvailable(contentFilterEngineProvider);
        if (engine == null) {
            throw new OpsAgentException(HTTP_NOT_IMPLEMENTED, "ContentFilterEngine not available");
        }
        try {
            return engine.reload(snapshot);
        } catch (IllegalArgumentException ex) {
            throw new OpsAgentException(HTTP_BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    public List<Map<String, Object>> listMarkedFilterHits(int limit) {
        StringRedisTemplate redis = getIfAvailable(redisTemplateProvider);
        if (redis == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 200));
        List<MapRecord<String, Object, Object>> records = redis.opsForStream().reverseRange(
                ContentFilterEngine.MARK_STREAM_KEY,
                Range.unbounded(),
                Limit.limit().count(safeLimit));
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(records.size());
        for (MapRecord<String, Object, Object> rec : records) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("streamId", rec.getId().getValue());
            rec.getValue().forEach((k, v) -> row.put(String.valueOf(k), v));
            out.add(row);
        }
        return out;
    }

    public Map<String, Object> diagnoseUser(String userId) {
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("nodeId", identityProvider.getNodeId());
        merged.put("module", identityProvider.getIdentity().module().getModuleKey());
        if (diagnosticsProviders != null) {
            for (OpsDiagnosticsProvider provider : diagnosticsProviders) {
                Map<String, Object> data = provider.diagnoseUser(userId);
                if (data != null && !data.isEmpty()) {
                    merged.putAll(data);
                }
            }
        }
        return merged;
    }

    public Map<String, Object> diagnoseConversation(String conversationId) {
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("nodeId", identityProvider.getNodeId());
        merged.put("module", identityProvider.getIdentity().module().getModuleKey());
        if (diagnosticsProviders != null) {
            for (OpsDiagnosticsProvider provider : diagnosticsProviders) {
                Map<String, Object> data = provider.diagnoseConversation(conversationId);
                if (data != null && !data.isEmpty()) {
                    merged.putAll(data);
                }
            }
        }
        StringRedisTemplate redis = getIfAvailable(redisTemplateProvider);
        if (redis != null) {
            String key = OpsConstants.REDIS_SEQ_CONV_PREFIX + conversationId;
            Map<Object, Object> seqHash = redis.opsForHash().entries(key);
            if (!seqHash.isEmpty()) {
                Map<String, Object> seqInfo = new LinkedHashMap<>();
                seqInfo.put("curr", seqHash.get("CURR"));
                seqInfo.put("last", seqHash.get("LAST"));
                merged.put("seqCache", seqInfo);
            }
        }
        return merged;
    }

    public Map<String, Object> diagnoseMessage(String msgId) {
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("nodeId", identityProvider.getNodeId());
        merged.put("module", identityProvider.getIdentity().module().getModuleKey());
        if (diagnosticsProviders != null) {
            for (OpsDiagnosticsProvider provider : diagnosticsProviders) {
                Map<String, Object> data = provider.diagnoseMessage(msgId);
                if (data != null && !data.isEmpty()) {
                    merged.putAll(data);
                }
            }
        }
        return merged;
    }

    public Map<String, Object> evictSeqCache(String conversationId) {
        StringRedisTemplate redis = getIfAvailable(redisTemplateProvider);
        if (redis == null) {
            throw new OpsAgentException(HTTP_NOT_IMPLEMENTED, "StringRedisTemplate not available");
        }
        String key = OpsConstants.REDIS_SEQ_CONV_PREFIX + conversationId;
        Boolean deleted = redis.delete(key);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("conversationId", conversationId);
        resp.put("redisKey", key);
        resp.put("evicted", Boolean.TRUE.equals(deleted));
        return resp;
    }

    private OpsQueueListenerDTO toListenerDto(QueueListenerControl.ListenerSnapshot snap) {
        OpsQueueListenerDTO dto = new OpsQueueListenerDTO();
        dto.setNodeId(identityProvider.getNodeId());
        dto.setListenerId(snap.listenerId());
        dto.setTopic(snap.topic());
        dto.setBackend(snap.backend());
        dto.setSupportsPause(snap.supportsPause());
        dto.setPaused(snap.paused());
        dto.setInFlight(snap.inFlight());
        return dto;
    }

    private int readInt(String key, int fallback) {
        String raw = environment.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private boolean readBoolean(String key, boolean fallback) {
        String raw = environment.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return Boolean.parseBoolean(raw.trim());
    }

    private static <T> T getIfAvailable(ObjectProvider<T> provider) {
        return provider == null ? null : provider.getIfAvailable();
    }
}
