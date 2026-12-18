package com.cheeseocean.im.opscenter.config;

import com.cheeseocean.im.common.api.enums.PublishStatusEnum;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.ops.OpsCapabilities;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigItemDTO;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigUpdateRequest;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigVersionDTO;
import com.cheeseocean.im.opscenter.audit.OpsAuditRepository;
import com.cheeseocean.im.opscenter.node.NodeDiscoveryService;
import com.cheeseocean.im.opscenter.node.OpsAgentClient;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 动态配置三态发布状态机服务（{@code PUBLISHING -> PUBLISHED / FAILED}）与版本回滚编排。
 *
 * @author xxxcrel
 */
@Service
public class RuntimeConfigPublisherService {

    private static final Logger log = CommonLoggers.OPS;

    private final OpsRuntimeConfigRepository repository;
    private final OpsAuditRepository auditRepository;
    private final NodeDiscoveryService discoveryService;
    private final OpsAgentClient agentClient;
    private final ObjectMapper objectMapper;

    public RuntimeConfigPublisherService(
            OpsRuntimeConfigRepository repository,
            OpsAuditRepository auditRepository,
            NodeDiscoveryService discoveryService,
            OpsAgentClient agentClient,
            ObjectMapper objectMapper) {
        this.repository = repository;
        this.auditRepository = auditRepository;
        this.discoveryService = discoveryService;
        this.agentClient = agentClient;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void reconcileOnStartup() {
        try {
            int reconciled = repository.failStuckPublishing();
            if (reconciled > 0) {
                log.warn("Reconciled {} stuck PUBLISHING runtime config versions to FAILED on startup", reconciled);
            }
        } catch (RuntimeException ex) {
            log.warn("Failed to reconcile stuck runtime config versions on startup (verify schema-ops.sql is applied): {}",
                    ex.getMessage());
        }
    }

    public List<OpsRuntimeConfigItemDTO> collectSchemas() {
        Map<String, OpsRuntimeConfigItemDTO> merged = new LinkedHashMap<>();
        for (NodeDiscoveryService.DiscoveredNode node : discoveryService.discoverNodes()) {
            try {
                for (OpsRuntimeConfigItemDTO item : agentClient.fetchRuntimeConfig(node)) {
                    merged.putIfAbsent(item.getModule() + ":" + item.getKey(), item);
                }
            } catch (Exception ignored) {
                // 单节点不可达跳过
            }
        }
        return new ArrayList<>(merged.values());
    }

    public List<OpsRuntimeConfigVersionDTO> listVersions(String moduleKey, int limit) {
        return repository.listVersions(moduleKey, limit);
    }

    public OpsRuntimeConfigVersionDTO publish(
            String moduleKey,
            Map<String, Object> values,
            String operator,
            String reason) {
        if (values == null || values.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "values must not be empty");
        }
        String snapshotJson = writeJson(values);
        String auditId = auditRepository.recordPending(
                operator, OpsCapabilities.RUNTIME_CONFIG, "MODULE", moduleKey, snapshotJson, reason);
        OpsRuntimeConfigVersionDTO versionDto = repository.createPublishingVersion(
                moduleKey, snapshotJson, snapshotJson, operator, reason);
        try {
            Map<String, Object> consulEnvelope = new LinkedHashMap<>();
            consulEnvelope.put("version", versionDto.getVersion());
            consulEnvelope.put("updatedAtMs", versionDto.getCreatedAt());
            consulEnvelope.put("values", values);
            agentClient.putConsulKvIfEnabled(
                    OpsConstants.CONSUL_KV_RUNTIME_PREFIX + moduleKey + OpsConstants.CONSUL_KV_CURRENT_SUFFIX,
                    writeJson(consulEnvelope));

            OpsRuntimeConfigUpdateRequest req = new OpsRuntimeConfigUpdateRequest();
            req.setVersion(versionDto.getVersion());
            req.setValues(values);
            req.setReason(reason);

            int appliedNodes = 0;
            for (NodeDiscoveryService.DiscoveredNode node : discoveryService.discoverNodes()) {
                if (!matchesModule(node.module(), moduleKey)) {
                    continue;
                }
                agentClient.applyRuntimeConfig(node, req, operator, auditId);
                appliedNodes++;
            }
            if (appliedNodes == 0) {
                log.warn("Published runtime config version={} for module={} with 0 live target nodes",
                        versionDto.getVersion(), moduleKey);
            }
            repository.updatePublishStatus(moduleKey, versionDto.getVersion(), PublishStatusEnum.PUBLISHED);
            versionDto.setPublishStatus(PublishStatusEnum.PUBLISHED.getCode());
            versionDto.setPublishedAt(System.currentTimeMillis());
            auditRepository.markCompleted(auditId, true, null);
            return versionDto;
        } catch (Exception ex) {
            repository.updatePublishStatus(moduleKey, versionDto.getVersion(), PublishStatusEnum.FAILED);
            auditRepository.markCompleted(auditId, false, ex.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, ex.getMessage(), ex);
        }
    }

    public OpsRuntimeConfigVersionDTO rollback(
            String moduleKey,
            long targetVersion,
            String operator,
            String reason) {
        OpsRuntimeConfigVersionDTO historical = repository.findVersion(moduleKey, targetVersion);
        if (historical == null) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "Runtime config version not found: " + moduleKey + "@" + targetVersion);
        }
        Map<String, Object> values;
        try {
            values = objectMapper.readValue(historical.getSnapshotJson(), new TypeReference<>() {
            });
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Corrupted snapshot_json", ex);
        }
        String effectiveReason = (reason == null || reason.isBlank())
                ? "回滚至版本 v" + targetVersion
                : reason;
        return publish(moduleKey, values, operator, effectiveReason);
    }

    private static boolean matchesModule(String nodeModule, String targetModuleKey) {
        return targetModuleKey.equalsIgnoreCase(nodeModule) || "all".equalsIgnoreCase(nodeModule);
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize runtime config JSON", ex);
        }
    }
}
