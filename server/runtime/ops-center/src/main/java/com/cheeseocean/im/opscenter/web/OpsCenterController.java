package com.cheeseocean.im.opscenter.web;

import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.queue.dlt.DltOperations;
import com.cheeseocean.im.common.core.queue.dlt.DltRedriveCommand;
import com.cheeseocean.im.common.core.queue.dlt.DltRedriveResult;
import com.cheeseocean.im.common.ops.OpsAgentHeaders;
import com.cheeseocean.im.common.ops.OpsCapabilities;
import com.cheeseocean.im.common.ops.dto.OpsAuditLogDTO;
import com.cheeseocean.im.common.ops.dto.OpsConnectionSummaryDTO;
import com.cheeseocean.im.common.ops.dto.OpsFilterRuleDTO;
import com.cheeseocean.im.common.ops.dto.OpsLifecycleRequest;
import com.cheeseocean.im.common.ops.dto.OpsLifecycleResponse;
import com.cheeseocean.im.common.ops.dto.OpsLogLevelRequest;
import com.cheeseocean.im.common.ops.dto.OpsLogLevelResponse;
import com.cheeseocean.im.common.ops.dto.OpsNodeInfoDTO;
import com.cheeseocean.im.common.ops.dto.OpsNodeViewDTO;
import com.cheeseocean.im.common.ops.dto.OpsQueueListenerDTO;
import com.cheeseocean.im.common.ops.dto.OpsQueueListenerStateRequest;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigItemDTO;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigUpdateRequest;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigVersionDTO;
import com.cheeseocean.im.opscenter.OpsCenterProperties;
import com.cheeseocean.im.opscenter.audit.OpsAuditRepository;
import com.cheeseocean.im.opscenter.config.RuntimeConfigPublisherService;
import com.cheeseocean.im.opscenter.filter.FilterRuleService;
import com.cheeseocean.im.opscenter.node.NodeDiscoveryService;
import com.cheeseocean.im.opscenter.node.OpsAgentClient;
import com.cheeseocean.im.opscenter.queue.KafkaQueueLagService;
import com.cheeseocean.im.opscenter.security.RequiresCapability;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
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
 * {@code ops-center} 核心管理 REST 控制器（{@code /ops-api/v1/**}）。
 *
 * @author xxxcrel
 */
@RestController
@RequestMapping("/ops-api/v1")
public class OpsCenterController {

    private final OpsCenterProperties properties;
    private final NodeDiscoveryService discoveryService;
    private final OpsAgentClient agentClient;
    private final OpsAuditRepository auditRepository;
    private final RuntimeConfigPublisherService runtimeConfigPublisherService;
    private final FilterRuleService filterRuleService;
    private final KafkaQueueLagService kafkaQueueLagService;
    private final ObjectProvider<DltOperations> dltOperationsProvider;
    private final ObjectMapper objectMapper;

    public OpsCenterController(
            OpsCenterProperties properties,
            NodeDiscoveryService discoveryService,
            OpsAgentClient agentClient,
            OpsAuditRepository auditRepository,
            RuntimeConfigPublisherService runtimeConfigPublisherService,
            FilterRuleService filterRuleService,
            KafkaQueueLagService kafkaQueueLagService,
            ObjectProvider<DltOperations> dltOperationsProvider,
            ObjectMapper objectMapper) {
        this.properties = properties;
        this.discoveryService = discoveryService;
        this.agentClient = agentClient;
        this.auditRepository = auditRepository;
        this.runtimeConfigPublisherService = runtimeConfigPublisherService;
        this.filterRuleService = filterRuleService;
        this.kafkaQueueLagService = kafkaQueueLagService;
        this.dltOperationsProvider = dltOperationsProvider;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/overview")
    @RequiresCapability(OpsCapabilities.NODE_VIEW)
    public Map<String, Object> getOverview() {
        List<OpsNodeViewDTO> nodes = listNodes();
        long reachableCount = nodes.stream().filter(OpsNodeViewDTO::isReachable).count();
        long totalConnections = 0L;
        long totalOnlineUsers = 0L;
        Map<String, Long> moduleCounts = new LinkedHashMap<>();

        for (OpsNodeViewDTO node : nodes) {
            moduleCounts.merge(node.getModule(), 1L, Long::sum);
            if (node.getInfo() != null) {
                totalConnections += node.getInfo().getActiveConnections();
                totalOnlineUsers += node.getInfo().getOnlineUsers();
            }
        }

        Map<String, String> links = new LinkedHashMap<>();
        links.put("grafana", properties.getGrafanaUrl());
        links.put("kafkaUi", properties.getKafkaUiUrl());
        links.put("consulUi", properties.getConsulUiUrl());
        links.put("prometheus", properties.getPrometheusUrl());

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("totalNodes", nodes.size());
        resp.put("reachableNodes", reachableCount);
        resp.put("totalConnections", totalConnections);
        resp.put("totalOnlineUsers", totalOnlineUsers);
        resp.put("moduleCounts", moduleCounts);
        resp.put("dltAvailable", dltOperationsProvider.getIfAvailable() != null);
        resp.put("externalLinks", links);
        resp.put("nodes", nodes);
        return resp;
    }

    @GetMapping("/nodes")
    @RequiresCapability(OpsCapabilities.NODE_VIEW)
    public List<OpsNodeViewDTO> listNodes() {
        List<NodeDiscoveryService.DiscoveredNode> discovered = discoveryService.discoverNodes();
        List<OpsNodeViewDTO> result = new ArrayList<>(discovered.size());
        for (NodeDiscoveryService.DiscoveredNode node : discovered) {
            result.add(probeNode(node));
        }
        return result;
    }

    @GetMapping("/nodes/{nodeId}")
    @RequiresCapability(OpsCapabilities.NODE_VIEW)
    public OpsNodeViewDTO getNode(@PathVariable String nodeId) {
        NodeDiscoveryService.DiscoveredNode node = discoveryService.findByNodeId(nodeId);
        if (node == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Node not found: " + nodeId);
        }
        return probeNode(node);
    }

    @PutMapping("/nodes/{nodeId}/log-level")
    @RequiresCapability(OpsCapabilities.RUNTIME_LOG)
    public OpsLogLevelResponse updateNodeLogLevel(
            @PathVariable String nodeId,
            @Valid @RequestBody OpsLogLevelRequest request,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        NodeDiscoveryService.DiscoveredNode node = discoveryService.findByNodeId(nodeId);
        if (node == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Node not found: " + nodeId);
        }
        String paramsJson = serializeQuietly(request);
        String auditId = auditRepository.recordPending(
                operator, OpsCapabilities.RUNTIME_LOG, "NODE", nodeId, paramsJson, request.getReason());
        try {
            OpsLogLevelResponse response = agentClient.updateLogLevel(node, request, operator, auditId);
            auditRepository.markCompleted(auditId, true, null);
            return response;
        } catch (Exception ex) {
            auditRepository.markCompleted(auditId, false, ex.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, ex.getMessage(), ex);
        }
    }

    @PutMapping("/nodes/{nodeId}/lifecycle")
    @RequiresCapability(OpsCapabilities.NODE_DRAIN)
    public OpsLifecycleResponse updateNodeLifecycle(
            @PathVariable String nodeId,
            @Valid @RequestBody OpsLifecycleRequest request,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        NodeDiscoveryService.DiscoveredNode node = discoveryService.findByNodeId(nodeId);
        if (node == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Node not found: " + nodeId);
        }
        String auditId = auditRepository.recordPending(
                operator, OpsCapabilities.NODE_DRAIN, "NODE", nodeId, serializeQuietly(request), request.getReason());
        try {
            OpsLifecycleResponse response = agentClient.updateLifecycle(node, request, operator, auditId);
            auditRepository.markCompleted(auditId, true, null);
            return response;
        } catch (Exception ex) {
            auditRepository.markCompleted(auditId, false, ex.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, ex.getMessage(), ex);
        }
    }

    @GetMapping("/queues/lag")
    @RequiresCapability(OpsCapabilities.QUEUE_VIEW)
    public Map<String, Object> getQueueLag() {
        return kafkaQueueLagService.snapshotLag();
    }

    @GetMapping("/queues/listeners")
    @RequiresCapability(OpsCapabilities.QUEUE_VIEW)
    public List<OpsQueueListenerDTO> listQueueListeners() {
        List<OpsQueueListenerDTO> all = new ArrayList<>();
        for (NodeDiscoveryService.DiscoveredNode node : discoveryService.discoverNodes()) {
            try {
                all.addAll(agentClient.fetchQueueListeners(node));
            } catch (Exception ignored) {
                // 单节点不可达跳过
            }
        }
        return all;
    }

    @PutMapping("/queues/listeners/{nodeId}/{listenerId}/state")
    @RequiresCapability(OpsCapabilities.QUEUE_PAUSE)
    public OpsQueueListenerDTO updateQueueListenerState(
            @PathVariable String nodeId,
            @PathVariable String listenerId,
            @RequestBody OpsQueueListenerStateRequest request,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        NodeDiscoveryService.DiscoveredNode node = discoveryService.findByNodeId(nodeId);
        if (node == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Node not found: " + nodeId);
        }
        String target = nodeId + "/" + listenerId;
        String auditId = auditRepository.recordPending(
                operator, OpsCapabilities.QUEUE_PAUSE, "QUEUE_LISTENER", target, serializeQuietly(request), request.getReason());
        try {
            OpsQueueListenerDTO response = agentClient.updateQueueListenerState(
                    node, listenerId, request, operator, auditId);
            auditRepository.markCompleted(auditId, true, null);
            return response;
        } catch (Exception ex) {
            auditRepository.markCompleted(auditId, false, ex.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, ex.getMessage(), ex);
        }
    }

    @GetMapping("/runtime-config/schema")
    @RequiresCapability(OpsCapabilities.RUNTIME_CONFIG_VIEW)
    public List<OpsRuntimeConfigItemDTO> getRuntimeConfigSchema() {
        return runtimeConfigPublisherService.collectSchemas();
    }

    @GetMapping("/runtime-config/versions")
    @RequiresCapability(OpsCapabilities.RUNTIME_CONFIG_VIEW)
    public List<OpsRuntimeConfigVersionDTO> listRuntimeConfigVersions(
            @RequestParam(required = false) String moduleKey,
            @RequestParam(defaultValue = "30") int limit) {
        return runtimeConfigPublisherService.listVersions(moduleKey, limit);
    }

    @PutMapping("/runtime-config/{moduleKey}")
    @RequiresCapability(OpsCapabilities.RUNTIME_CONFIG)
    public OpsRuntimeConfigVersionDTO publishRuntimeConfig(
            @PathVariable String moduleKey,
            @RequestBody OpsRuntimeConfigUpdateRequest request,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        return runtimeConfigPublisherService.publish(
                moduleKey, request.getValues(), operator, request.getReason());
    }

    @PostMapping("/runtime-config/{moduleKey}/rollback/{version}")
    @RequiresCapability(OpsCapabilities.RUNTIME_CONFIG)
    public OpsRuntimeConfigVersionDTO rollbackRuntimeConfig(
            @PathVariable String moduleKey,
            @PathVariable long version,
            @RequestParam(required = false) String reason,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        return runtimeConfigPublisherService.rollback(moduleKey, version, operator, reason);
    }

    @GetMapping("/filter/rules")
    @RequiresCapability(OpsCapabilities.FILTER_VIEW)
    public List<OpsFilterRuleDTO> listFilterRules() {
        return filterRuleService.listRules();
    }

    @PostMapping("/filter/rules")
    @RequiresCapability(OpsCapabilities.FILTER_RULE)
    public OpsFilterRuleDTO createFilterRule(
            @RequestBody OpsFilterRuleDTO rule,
            @RequestParam(required = false) String reason,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        return filterRuleService.saveRule(rule, operator, reason);
    }

    @PutMapping("/filter/rules/{ruleId}")
    @RequiresCapability(OpsCapabilities.FILTER_RULE)
    public OpsFilterRuleDTO updateFilterRule(
            @PathVariable long ruleId,
            @RequestBody OpsFilterRuleDTO rule,
            @RequestParam(required = false) String reason,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        rule.setRuleId(ruleId);
        return filterRuleService.saveRule(rule, operator, reason);
    }

    @DeleteMapping("/filter/rules/{ruleId}")
    @RequiresCapability(OpsCapabilities.FILTER_RULE)
    public Map<String, Object> deleteFilterRule(
            @PathVariable long ruleId,
            @RequestParam(required = false) String reason,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        filterRuleService.deleteRule(ruleId, operator, reason);
        return Map.of("deleted", true, "ruleId", ruleId);
    }

    @PostMapping("/filter/publish")
    @RequiresCapability(OpsCapabilities.FILTER_PUBLISH)
    public Map<String, Object> publishFilterRules(
            @RequestParam(required = false) String reason,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        return filterRuleService.publishSnapshot(operator, reason);
    }

    @GetMapping("/filter/marked")
    @RequiresCapability(OpsCapabilities.FILTER_VIEW)
    public List<Map<String, Object>> listMarkedFilterHits(@RequestParam(defaultValue = "50") int limit) {
        for (NodeDiscoveryService.DiscoveredNode node : discoveryService.discoverNodes()) {
            if (!"postoffice".equals(node.module())
                    && !"postmaster".equals(node.module())
                    && !"all".equals(node.module())) {
                continue;
            }
            try {
                return agentClient.fetchMarkedFilterHits(node, Math.max(1, Math.min(limit, 200)));
            } catch (Exception ignored) {
                // 单节点不可达继续尝试下一个节点
            }
        }
        return List.of();
    }

    @GetMapping("/connections/distribution")
    @RequiresCapability(OpsCapabilities.NODE_VIEW)
    public Map<String, Object> getConnectionDistribution() {
        List<NodeDiscoveryService.DiscoveredNode> nodes = discoveryService.discoverNodes();
        long totalConnections = 0L;
        long totalOnlineUsers = 0L;
        Map<String, Long> byPlatform = new LinkedHashMap<>();
        Map<String, Long> byTransport = new LinkedHashMap<>();
        List<OpsConnectionSummaryDTO> perNode = new ArrayList<>();

        for (NodeDiscoveryService.DiscoveredNode node : nodes) {
            if (!"postoffice".equals(node.module()) && !"all".equals(node.module())) {
                continue;
            }
            try {
                OpsConnectionSummaryDTO summary = agentClient.fetchConnectionSummary(node);
                perNode.add(summary);
                totalConnections += summary.getTotalConnections();
                totalOnlineUsers += summary.getOnlineUsers();
                if (summary.getByPlatform() != null) {
                    summary.getByPlatform().forEach((k, v) -> byPlatform.merge(k, v, Long::sum));
                }
                if (summary.getByTransport() != null) {
                    summary.getByTransport().forEach((k, v) -> byTransport.merge(k, v, Long::sum));
                }
            } catch (Exception ignored) {
                // 单节点不可达不影响其余节点聚合视图
            }
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("totalConnections", totalConnections);
        resp.put("totalOnlineUsers", totalOnlineUsers);
        resp.put("byPlatform", byPlatform);
        resp.put("byTransport", byTransport);
        resp.put("nodes", perNode);
        return resp;
    }

    @GetMapping("/dlt/{topic}/partitions/{partition}")
    @RequiresCapability(OpsCapabilities.DLT_VIEW)
    public Object listDltRecords(
            @PathVariable String topic,
            @PathVariable int partition,
            @RequestParam(defaultValue = "-1") long after,
            @RequestParam(defaultValue = "50") int limit) {
        DltOperations dltOperations = dltOperationsProvider.getIfAvailable();
        if (dltOperations == null) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_IMPLEMENTED,
                    "QUEUE_BACKEND_UNSUPPORTED: DLT 查询仅在 Kafka 模式可用");
        }
        return dltOperations.list(topic, partition, after, Math.max(1, Math.min(200, limit)));
    }

    @PostMapping("/dlt/{topic}/partitions/{partition}/offsets/{offset}/redrive")
    @RequiresCapability(OpsCapabilities.DLT_REDRIVE)
    public DltRedriveResult redriveDltRecord(
            @PathVariable String topic,
            @PathVariable int partition,
            @PathVariable long offset,
            @RequestBody Map<String, String> body,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        DltOperations dltOperations = dltOperationsProvider.getIfAvailable();
        if (dltOperations == null) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_IMPLEMENTED,
                    "QUEUE_BACKEND_UNSUPPORTED: DLT 重放仅在 Kafka 模式可用");
        }
        String reason = body == null ? "" : body.getOrDefault("reason", "").trim();
        String expectedChecksum = body == null ? "" : body.getOrDefault("expectedChecksum", "").trim();
        if (reason.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "reason must not be blank for DLT redrive");
        }
        String target = topic + "#" + partition + "@" + offset;
        String auditId = auditRepository.recordPending(
                operator, OpsCapabilities.DLT_REDRIVE, "DLT_RECORD", target, serializeQuietly(body), reason);
        try {
            DltRedriveCommand cmd = new DltRedriveCommand(
                    auditId, topic, partition, offset, expectedChecksum, operator, reason);
            DltRedriveResult result = dltOperations.redrive(cmd);
            auditRepository.markCompleted(auditId, true, null);
            return result;
        } catch (Exception ex) {
            auditRepository.markCompleted(auditId, false, ex.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, ex.getMessage(), ex);
        }
    }

    @GetMapping("/diagnostics/{kind}/{targetId}")
    @RequiresCapability(OpsCapabilities.DIAGNOSTICS_VIEW)
    public Map<String, Object> diagnoseEntity(
            @PathVariable String kind,
            @PathVariable String targetId) {
        if (!OpsConstants.DIAG_KIND_USER.equals(kind)
                && !OpsConstants.DIAG_KIND_CONVERSATION.equals(kind)
                && !OpsConstants.DIAG_KIND_MESSAGE.equals(kind)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported diagnostic kind: " + kind);
        }
        List<Map<String, Object>> nodeResults = new ArrayList<>();
        for (NodeDiscoveryService.DiscoveredNode node : discoveryService.discoverNodes()) {
            try {
                nodeResults.add(agentClient.fetchDiagnostics(node, kind, targetId));
            } catch (Exception ignored) {
                // 单节点不可达跳过
            }
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("kind", kind);
        resp.put("targetId", targetId);
        resp.put("nodes", nodeResults);
        return resp;
    }

    @PostMapping("/repair/seq-cache/{conversationId}")
    @RequiresCapability(OpsCapabilities.REPAIR_SEQ_CACHE)
    public Map<String, Object> repairSeqCache(
            @PathVariable String conversationId,
            @RequestParam(defaultValue = "手动驱逐会话 seq 缓存") String reason,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        String auditId = auditRepository.recordPending(
                operator, OpsCapabilities.REPAIR_SEQ_CACHE, "CONVERSATION", conversationId,
                "{\"conversationId\":\"" + conversationId + "\"}", reason);
        try {
            for (NodeDiscoveryService.DiscoveredNode node : discoveryService.discoverNodes()) {
                if ("postmaster".equals(node.module()) || "all".equals(node.module())) {
                    Map<String, Object> res = agentClient.evictSeqCache(node, conversationId, operator, auditId);
                    auditRepository.markCompleted(auditId, true, null);
                    return res;
                }
            }
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No reachable postmaster/all node found");
        } catch (ResponseStatusException ex) {
            auditRepository.markCompleted(auditId, false, ex.getReason());
            throw ex;
        } catch (Exception ex) {
            auditRepository.markCompleted(auditId, false, ex.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, ex.getMessage(), ex);
        }
    }

    @GetMapping("/audit")
    @RequiresCapability(OpsCapabilities.AUDIT_VIEW)
    public List<OpsAuditLogDTO> listAuditLogs(@RequestParam(defaultValue = "50") int limit) {
        return auditRepository.listRecent(limit);
    }

    private OpsNodeViewDTO probeNode(NodeDiscoveryService.DiscoveredNode node) {
        OpsNodeViewDTO view = new OpsNodeViewDTO();
        view.setNodeId(node.nodeId());
        view.setModule(node.module());
        view.setManagementHost(node.host());
        view.setManagementPort(node.port());
        view.setDiscoverySource(node.discoverySource());
        try {
            OpsNodeInfoDTO info = agentClient.fetchNodeInfo(node);
            view.setReachable(true);
            view.setInfo(info);
            if (info.getNodeId() != null && !info.getNodeId().isBlank()) {
                view.setNodeId(info.getNodeId());
            }
            if (info.getModule() != null && !info.getModule().isBlank()) {
                view.setModule(info.getModule());
            }
            view.setApplicationName(info.getApplicationName());
            view.setClusterId(info.getClusterId());
        } catch (Exception ex) {
            view.setReachable(false);
            view.setProbeError(ex.getMessage());
        }
        return view;
    }

    private String serializeQuietly(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "{}";
        }
    }
}
