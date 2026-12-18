package com.cheeseocean.im.opscenter.node;

import com.cheeseocean.im.common.ops.OpsAgentHeaders;
import com.cheeseocean.im.common.ops.OpsEndpoints;
import com.cheeseocean.im.common.ops.dto.OpsConnectionSummaryDTO;
import com.cheeseocean.im.common.ops.dto.OpsFilterSnapshotDTO;
import com.cheeseocean.im.common.ops.dto.OpsFilterStatusDTO;
import com.cheeseocean.im.common.ops.dto.OpsLifecycleRequest;
import com.cheeseocean.im.common.ops.dto.OpsLifecycleResponse;
import com.cheeseocean.im.common.ops.dto.OpsLogLevelRequest;
import com.cheeseocean.im.common.ops.dto.OpsLogLevelResponse;
import com.cheeseocean.im.common.ops.dto.OpsNodeInfoDTO;
import com.cheeseocean.im.common.ops.dto.OpsQueueListenerDTO;
import com.cheeseocean.im.common.ops.dto.OpsQueueListenerStateRequest;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigItemDTO;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigUpdateRequest;
import com.cheeseocean.im.opscenter.OpsCenterProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * {@code ops-center} 访问业务节点管理端口 {@code /ops/**} 与 Consul KV 的内网 {@link RestClient} 客户端。
 *
 * @author xxxcrel
 */
@Component
public class OpsAgentClient {

    private static final String CONSUL_KV_PATH_PREFIX = "/v1/kv/";

    private final OpsCenterProperties properties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public OpsAgentClient(OpsCenterProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        Duration timeout = Duration.ofMillis(Math.max(500L, properties.getAgentTimeoutMs()));
        HttpClient pooledClient = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(pooledClient);
        factory.setReadTimeout(timeout);
        this.restClient = RestClient.builder()
                .requestFactory(factory)
                .build();
    }

    public OpsNodeInfoDTO fetchNodeInfo(NodeDiscoveryService.DiscoveredNode node) throws Exception {
        return getJson(node, OpsEndpoints.NODE, OpsNodeInfoDTO.class);
    }

    public OpsConnectionSummaryDTO fetchConnectionSummary(NodeDiscoveryService.DiscoveredNode node) throws Exception {
        return getJson(node, OpsEndpoints.CONNECTIONS_SUMMARY, OpsConnectionSummaryDTO.class);
    }

    public OpsLifecycleResponse updateLifecycle(
            NodeDiscoveryService.DiscoveredNode node,
            OpsLifecycleRequest payload,
            String operator,
            String auditId) throws Exception {
        return putJson(node, OpsEndpoints.LIFECYCLE, payload, operator, auditId, OpsLifecycleResponse.class);
    }

    public List<OpsQueueListenerDTO> fetchQueueListeners(NodeDiscoveryService.DiscoveredNode node) throws Exception {
        return getJsonType(node, OpsEndpoints.QUEUE_LISTENERS, new TypeReference<>() {
        });
    }

    public OpsQueueListenerDTO updateQueueListenerState(
            NodeDiscoveryService.DiscoveredNode node,
            String listenerId,
            OpsQueueListenerStateRequest payload,
            String operator,
            String auditId) throws Exception {
        String encoded = URLEncoder.encode(listenerId, StandardCharsets.UTF_8);
        return putJson(
                node,
                OpsEndpoints.QUEUE_LISTENERS + "/" + encoded + "/state",
                payload,
                operator,
                auditId,
                OpsQueueListenerDTO.class);
    }

    public OpsLogLevelResponse updateLogLevel(
            NodeDiscoveryService.DiscoveredNode node,
            OpsLogLevelRequest payload,
            String operator,
            String auditId) throws Exception {
        return putJson(node, OpsEndpoints.LOG_LEVEL, payload, operator, auditId, OpsLogLevelResponse.class);
    }

    public List<OpsRuntimeConfigItemDTO> fetchRuntimeConfig(NodeDiscoveryService.DiscoveredNode node) throws Exception {
        return getJsonType(node, OpsEndpoints.RUNTIME_CONFIG, new TypeReference<>() {
        });
    }

    public List<OpsRuntimeConfigItemDTO> applyRuntimeConfig(
            NodeDiscoveryService.DiscoveredNode node,
            OpsRuntimeConfigUpdateRequest payload,
            String operator,
            String auditId) throws Exception {
        return putJsonType(node, OpsEndpoints.RUNTIME_CONFIG, payload, operator, auditId, new TypeReference<>() {
        });
    }

    public OpsFilterStatusDTO applyFilterSnapshot(
            NodeDiscoveryService.DiscoveredNode node,
            OpsFilterSnapshotDTO snapshot,
            String operator,
            String auditId) throws Exception {
        return putJson(node, OpsEndpoints.FILTER_SNAPSHOT, snapshot, operator, auditId, OpsFilterStatusDTO.class);
    }

    public List<Map<String, Object>> fetchMarkedFilterHits(
            NodeDiscoveryService.DiscoveredNode node,
            int limit) throws Exception {
        return getJsonType(node, OpsEndpoints.FILTER_MARKED + "?limit=" + limit, new TypeReference<>() {
        });
    }

    public Map<String, Object> fetchDiagnostics(
            NodeDiscoveryService.DiscoveredNode node,
            String kind,
            String targetId) throws Exception {
        String encoded = URLEncoder.encode(targetId, StandardCharsets.UTF_8);
        return getJsonType(node, OpsEndpoints.DIAGNOSTICS_PREFIX + kind + "/" + encoded, new TypeReference<>() {
        });
    }

    public Map<String, Object> evictSeqCache(
            NodeDiscoveryService.DiscoveredNode node,
            String conversationId,
            String operator,
            String auditId) throws Exception {
        String encoded = URLEncoder.encode(conversationId, StandardCharsets.UTF_8);
        String body = restClient.post()
                .uri(buildUri(node, OpsEndpoints.REPAIR_SEQ_CACHE_PREFIX + encoded))
                .header(OpsAgentHeaders.OPERATOR, operator)
                .header(OpsAgentHeaders.AUDIT_ID, auditId)
                .retrieve()
                .body(String.class);
        return objectMapper.readValue(body == null ? "{}" : body, new TypeReference<>() {
        });
    }

    public void putConsulKvIfEnabled(String keyPath, String jsonValue) {
        if (!properties.isConsulEnabled()) {
            return;
        }
        String baseUrl = properties.getConsulUrl().replaceAll("/+$", "");
        restClient.put()
                .uri(URI.create(baseUrl + CONSUL_KV_PATH_PREFIX + keyPath))
                .contentType(MediaType.APPLICATION_JSON)
                .body(jsonValue)
                .retrieve()
                .toBodilessEntity();
    }

    private <T> T putJson(
            NodeDiscoveryService.DiscoveredNode node,
            String path,
            Object payload,
            String operator,
            String auditId,
            Class<T> type) throws Exception {
        String raw = executePut(node, path, payload, operator, auditId);
        return objectMapper.readValue(raw, type);
    }

    private <T> T putJsonType(
            NodeDiscoveryService.DiscoveredNode node,
            String path,
            Object payload,
            String operator,
            String auditId,
            TypeReference<T> typeRef) throws Exception {
        String raw = executePut(node, path, payload, operator, auditId);
        return objectMapper.readValue(raw, typeRef);
    }

    private String executePut(
            NodeDiscoveryService.DiscoveredNode node,
            String path,
            Object payload,
            String operator,
            String auditId) throws Exception {
        String requestBody = objectMapper.writeValueAsString(payload);
        String responseBody = restClient.put()
                .uri(buildUri(node, path))
                .contentType(MediaType.APPLICATION_JSON)
                .header(OpsAgentHeaders.OPERATOR, operator)
                .header(OpsAgentHeaders.AUDIT_ID, auditId)
                .body(requestBody)
                .retrieve()
                .body(String.class);
        return responseBody == null ? "{}" : responseBody;
    }

    private <T> T getJson(NodeDiscoveryService.DiscoveredNode node, String path, Class<T> type) throws Exception {
        String responseBody = restClient.get()
                .uri(buildUri(node, path))
                .retrieve()
                .body(String.class);
        return objectMapper.readValue(responseBody == null ? "{}" : responseBody, type);
    }

    private <T> T getJsonType(
            NodeDiscoveryService.DiscoveredNode node,
            String path,
            TypeReference<T> typeRef) throws Exception {
        String responseBody = restClient.get()
                .uri(buildUri(node, path))
                .retrieve()
                .body(String.class);
        return objectMapper.readValue(responseBody == null ? "[]" : responseBody, typeRef);
    }

    private static URI buildUri(NodeDiscoveryService.DiscoveredNode node, String path) {
        return URI.create("http://" + node.host() + ":" + node.port() + path);
    }
}
