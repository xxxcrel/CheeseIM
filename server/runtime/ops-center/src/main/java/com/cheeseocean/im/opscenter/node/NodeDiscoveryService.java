package com.cheeseocean.im.opscenter.node;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.opscenter.OpsCenterProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 业务节点目录发现服务：支持 Consul {@code cheeseim-node} 动态发现与 {@code all-in-one} 静态配置直连。
 *
 * @author xxxcrel
 */
@Service
public class NodeDiscoveryService {

    private static final String CONSUL_CATALOG_SERVICE_PATH =
            "/v1/catalog/service/" + OpsConstants.CONSUL_SERVICE_NAME;
    private static final String DEFAULT_HOST = "127.0.0.1";

    private final OpsCenterProperties properties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public NodeDiscoveryService(
            OpsCenterProperties properties,
            ObjectMapper objectMapper,
            ObjectProvider<RestClient> restClientProvider) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.restClient = restClientProvider.getIfAvailable(RestClient::create);
    }

    public List<DiscoveredNode> discoverNodes() {
        Map<String, DiscoveredNode> merged = new LinkedHashMap<>();
        if (properties.isConsulEnabled()) {
            for (DiscoveredNode node : fetchFromConsul()) {
                merged.put(node.nodeId(), node);
            }
        }
        if (properties.getStaticNodes() != null) {
            for (OpsCenterProperties.StaticNode staticNode : properties.getStaticNodes()) {
                if (staticNode == null || staticNode.getNodeId() == null || staticNode.getNodeId().isBlank()) {
                    continue;
                }
                merged.putIfAbsent(staticNode.getNodeId().trim(), new DiscoveredNode(
                        staticNode.getNodeId().trim(),
                        staticNode.getModule(),
                        staticNode.getHost(),
                        staticNode.getPort(),
                        OpsConstants.DISCOVERY_SOURCE_STATIC));
            }
        }
        return new ArrayList<>(merged.values());
    }

    public DiscoveredNode findByNodeId(String nodeId) {
        for (DiscoveredNode node : discoverNodes()) {
            if (node.nodeId().equals(nodeId)) {
                return node;
            }
        }
        return null;
    }

    private List<DiscoveredNode> fetchFromConsul() {
        String baseUrl = properties.getConsulUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            return List.of();
        }
        String normalized = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        try {
            String body = restClient.get()
                    .uri(normalized + CONSUL_CATALOG_SERVICE_PATH)
                    .retrieve()
                    .body(String.class);
            if (body == null || body.isBlank()) {
                return List.of();
            }
            JsonNode array = objectMapper.readTree(body);
            if (!array.isArray()) {
                return List.of();
            }
            List<DiscoveredNode> result = new ArrayList<>();
            for (JsonNode entry : array) {
                JsonNode meta = entry.path("ServiceMeta");
                String nodeId = textOrDefault(meta.path("nodeId").asText(""), entry.path("ServiceID").asText(""));
                if (nodeId.isBlank()) {
                    continue;
                }
                String module = textOrDefault(meta.path("module").asText(""), OpsConstants.TAG_UNKNOWN);
                String host = textOrDefault(
                        entry.path("ServiceAddress").asText(""),
                        entry.path("Address").asText(DEFAULT_HOST));
                int port = entry.path("ServicePort").asInt(0);
                if (port > 0) {
                    result.add(new DiscoveredNode(
                            nodeId, module, host, port, OpsConstants.DISCOVERY_SOURCE_CONSUL));
                }
            }
            return result;
        } catch (Exception ex) {
            CommonLoggers.OPS.warn("event=consul_catalog_query_failed service={} exception={}",
                    OpsConstants.CONSUL_SERVICE_NAME, SafeLogSanitizer.exceptionSummary(ex));
            return List.of();
        }
    }

    private static String textOrDefault(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    public record DiscoveredNode(
            String nodeId,
            String module,
            String host,
            int port,
            String discoverySource) {
    }
}
