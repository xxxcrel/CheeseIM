package com.cheeseocean.im.infra.ops;

import com.cheeseocean.im.common.core.node.NodeIdentity;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.node.NodeLifecycleState;
import com.cheeseocean.im.common.core.ops.OpsConnectionSummaryProvider;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.ops.OpsDiagnosticsProvider;
import com.cheeseocean.im.common.core.queue.QueueListenerControl;
import com.cheeseocean.im.common.ops.OpsAgentHeaders;
import com.cheeseocean.im.common.ops.OpsEndpoints;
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
import jakarta.validation.Valid;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.core.env.Environment;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 业务节点管理端口内嵌运维控制器（仅挂载于管理子上下文 {@code /ops/**}）。
 *
 * @author xxxcrel
 */
@RestController
@RequestMapping(OpsEndpoints.BASE)
public class OpsAgentEndpointController {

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

    public OpsAgentEndpointController(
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

    @GetMapping("/node")
    public OpsNodeInfoDTO getNodeInfo() {
        NodeIdentity id = identityProvider.getIdentity();
        ApplicationAvailability availability = availabilityProvider.getIfAvailable();
        boolean readinessUp = availability == null
                || availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC;
        LifecycleController lc = lifecycleControllerProvider.getIfAvailable();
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
        RuntimeTunableRegistry configRegistry = runtimeTunableRegistryProvider.getIfAvailable();
        ContentFilterEngine filterEngine = contentFilterEngineProvider.getIfAvailable();
        dto.setRuntimeConfigVersion(configRegistry == null ? 0L : configRegistry.activeVersion());
        dto.setFilterRuleVersion(filterEngine == null ? 0L : filterEngine.activeVersion());
        dto.setActiveLogOverrides(logLevelManager.snapshotActiveOverrides());

        OpsConnectionSummaryProvider connProvider = connectionSummaryProvider.getIfAvailable();
        if (connProvider != null) {
            OpsConnectionSummaryProvider.ConnectionSummarySnapshot snap = connProvider.capture();
            dto.setActiveConnections(snap.totalConnections());
            dto.setOnlineUsers(snap.onlineUsers());
        }
        dto.setListeningPorts(collectListeningPorts(id.module().getModuleKey()));
        return dto;
    }

    List<OpsListeningPortDTO> collectListeningPorts(String moduleKey) {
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
                case "postbook" -> "名录 HTTP 端口";
                case "postdepot" -> "富媒体 HTTP 端口";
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

    @PutMapping("/lifecycle")
    public OpsLifecycleResponse updateLifecycle(
            @Valid @RequestBody OpsLifecycleRequest request,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        if (!"DRAINING".equalsIgnoreCase(request.getTargetState())) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Only targetState=DRAINING is supported");
        }
        LifecycleController lc = lifecycleControllerProvider.getIfAvailable();
        if (lc == null) {
            throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED, "LifecycleController not available");
        }
        NodeLifecycleState nextState = lc.triggerDrain(
                request.getDeadlineSeconds(), request.getReason(), operator);
        ApplicationAvailability availability = availabilityProvider.getIfAvailable();
        boolean readinessUp = availability == null
                || availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC;

        OpsLifecycleResponse resp = new OpsLifecycleResponse();
        resp.setNodeId(identityProvider.getNodeId());
        resp.setLifecycleState(nextState.name());
        resp.setReadinessUp(readinessUp);
        resp.setDeadlineSeconds(request.getDeadlineSeconds());
        return resp;
    }

    @GetMapping("/queue/listeners")
    public List<OpsQueueListenerDTO> listQueueListeners() {
        QueueListenerControl control = queueListenerControlProvider.getIfAvailable();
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

    @PutMapping("/queue/listeners/{id}/state")
    public OpsQueueListenerDTO updateQueueListenerState(
            @PathVariable("id") String listenerId,
            @RequestBody OpsQueueListenerStateRequest request) {
        QueueListenerControl control = queueListenerControlProvider.getIfAvailable();
        if (control == null) {
            throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED, "QueueListenerControl not available");
        }
        try {
            QueueListenerControl.ListenerSnapshot snapshot = request.isPaused()
                    ? control.pause(listenerId)
                    : control.resume(listenerId);
            return toListenerDto(snapshot);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
    }

    @PutMapping("/log-level")
    public OpsLogLevelResponse updateLogLevel(
            @Valid @RequestBody OpsLogLevelRequest request,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        return logLevelManager.applyTemporaryLevel(
                request.getLoggerName(),
                request.getLevel(),
                request.getTtlSeconds(),
                operator);
    }

    @GetMapping("/connections/summary")
    public OpsConnectionSummaryDTO getConnectionSummary() {
        OpsConnectionSummaryDTO dto = new OpsConnectionSummaryDTO();
        dto.setNodeId(identityProvider.getNodeId());
        OpsConnectionSummaryProvider connProvider = connectionSummaryProvider.getIfAvailable();
        if (connProvider != null) {
            OpsConnectionSummaryProvider.ConnectionSummarySnapshot snap = connProvider.capture();
            dto.setTotalConnections(snap.totalConnections());
            dto.setOnlineUsers(snap.onlineUsers());
            dto.setByPlatform(snap.byPlatform());
            dto.setByTransport(snap.byTransport());
        }
        return dto;
    }

    @GetMapping("/runtime-config")
    public List<OpsRuntimeConfigItemDTO> getRuntimeConfig() {
        RuntimeTunableRegistry registry = runtimeTunableRegistryProvider.getIfAvailable();
        return registry == null ? List.of() : registry.listItems();
    }

    @PutMapping("/runtime-config")
    public List<OpsRuntimeConfigItemDTO> applyRuntimeConfig(
            @RequestBody OpsRuntimeConfigUpdateRequest request) {
        RuntimeTunableRegistry registry = runtimeTunableRegistryProvider.getIfAvailable();
        if (registry == null) {
            throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED, "RuntimeTunableRegistry not available");
        }
        try {
            return registry.apply(request.getVersion(), request.getValues());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @GetMapping("/filter/status")
    public OpsFilterStatusDTO getFilterStatus() {
        ContentFilterEngine engine = contentFilterEngineProvider.getIfAvailable();
        if (engine == null) {
            return new OpsFilterStatusDTO();
        }
        return engine.status();
    }

    @PutMapping("/filter/snapshot")
    public OpsFilterStatusDTO applyFilterSnapshot(@RequestBody OpsFilterSnapshotDTO snapshot) {
        ContentFilterEngine engine = contentFilterEngineProvider.getIfAvailable();
        if (engine == null) {
            throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED, "ContentFilterEngine not available");
        }
        try {
            return engine.reload(snapshot);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @GetMapping("/filter/marked")
    public List<Map<String, Object>> listMarkedFilterHits(
            @RequestParam(defaultValue = "50") int limit) {
        StringRedisTemplate redis = redisTemplateProvider.getIfAvailable();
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

    @GetMapping("/diagnostics/user/{userId}")
    public Map<String, Object> diagnoseUser(@PathVariable String userId) {
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("nodeId", identityProvider.getNodeId());
        merged.put("module", identityProvider.getIdentity().module().getModuleKey());
        for (OpsDiagnosticsProvider provider : diagnosticsProviders) {
            Map<String, Object> data = provider.diagnoseUser(userId);
            if (data != null && !data.isEmpty()) {
                merged.putAll(data);
            }
        }
        return merged;
    }

    @GetMapping("/diagnostics/conversation/{conversationId}")
    public Map<String, Object> diagnoseConversation(@PathVariable String conversationId) {
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("nodeId", identityProvider.getNodeId());
        merged.put("module", identityProvider.getIdentity().module().getModuleKey());
        for (OpsDiagnosticsProvider provider : diagnosticsProviders) {
            Map<String, Object> data = provider.diagnoseConversation(conversationId);
            if (data != null && !data.isEmpty()) {
                merged.putAll(data);
            }
        }
        StringRedisTemplate redis = redisTemplateProvider.getIfAvailable();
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

    @GetMapping("/diagnostics/message/{msgId}")
    public Map<String, Object> diagnoseMessage(@PathVariable String msgId) {
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("nodeId", identityProvider.getNodeId());
        merged.put("module", identityProvider.getIdentity().module().getModuleKey());
        for (OpsDiagnosticsProvider provider : diagnosticsProviders) {
            Map<String, Object> data = provider.diagnoseMessage(msgId);
            if (data != null && !data.isEmpty()) {
                merged.putAll(data);
            }
        }
        return merged;
    }

    @PostMapping("/repair/seq-cache/{conversationId}")
    public Map<String, Object> evictSeqCache(@PathVariable String conversationId) {
        StringRedisTemplate redis = redisTemplateProvider.getIfAvailable();
        if (redis == null) {
            throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED, "StringRedisTemplate not available");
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
}
