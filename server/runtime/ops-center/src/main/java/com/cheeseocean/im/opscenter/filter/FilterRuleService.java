package com.cheeseocean.im.opscenter.filter;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.FilterActionEnum;
import com.cheeseocean.im.common.api.enums.FilterRuleTypeEnum;
import com.cheeseocean.im.common.api.enums.PublishStatusEnum;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.ops.OpsCapabilities;
import com.cheeseocean.im.common.ops.dto.OpsFilterRuleDTO;
import com.cheeseocean.im.common.ops.dto.OpsFilterSnapshotDTO;
import com.cheeseocean.im.opscenter.audit.OpsAuditRepository;
import com.cheeseocean.im.opscenter.node.NodeDiscoveryService;
import com.cheeseocean.im.opscenter.node.OpsAgentClient;
import com.cheeseocean.im.opscenter.web.OpsApiException;
import com.cheeseocean.im.opscenter.web.OpsErrorMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 消息内容过滤规则 CRUD 与三态快照发布服务。
 *
 * @author xxxcrel
 */
@Service
@RequiredArgsConstructor
public class FilterRuleService {

    public static final int MAX_REGEX_RULES = 200;
    public static final int MAX_SNAPSHOT_BYTES = 256 * 1024;

    private final OpsFilterRuleRepository repository;
    private final OpsAuditRepository auditRepository;
    private final NodeDiscoveryService discoveryService;
    private final OpsAgentClient agentClient;
    private final ObjectMapper objectMapper;

    public List<OpsFilterRuleDTO> listRules() {
        return repository.listRules();
    }

    public OpsFilterRuleDTO saveRule(OpsFilterRuleDTO rule, String operator, String reason) {
        if (rule == null || rule.getPattern() == null || rule.getPattern().isBlank()) {
            throw new OpsApiException(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_PARAM);
        }
        FilterRuleTypeEnum type;
        try {
            type = FilterRuleTypeEnum.fromCode(rule.getRuleType());
            FilterActionEnum.fromCode(rule.getAction());
        } catch (IllegalArgumentException ex) {
            throw new OpsApiException(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_PARAM, ex);
        }
        if (type == FilterRuleTypeEnum.REGEX && rule.isEnabled()) {
            long enabledRegex = repository.listRules().stream()
                    .filter(OpsFilterRuleDTO::isEnabled)
                    .filter(r -> r.getRuleType() == FilterRuleTypeEnum.REGEX.getCode())
                    .filter(r -> rule.getRuleId() == null || !rule.getRuleId().equals(r.getRuleId()))
                    .count();
            if (enabledRegex >= MAX_REGEX_RULES) {
                throw new OpsApiException(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_PARAM);
            }
        }
        String auditId = auditRepository.recordPending(
                operator, OpsCapabilities.FILTER_RULE, "FILTER_RULE",
                rule.getRuleId() == null ? "NEW" : Long.toString(rule.getRuleId()),
                serializeQuietly(rule), reason);
        try {
            OpsFilterRuleDTO saved = repository.saveRule(rule, operator);
            auditRepository.markCompleted(auditId, true, null);
            return saved;
        } catch (Exception ex) {
            auditRepository.markCompleted(auditId, false,
                    OpsErrorMapper.safeFailureSummary(ErrorCode.INTERNAL_ERROR, ex));
            throw new OpsApiException(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCode.INTERNAL_ERROR, ex);
        }
    }

    public void deleteRule(long ruleId, String operator, String reason) {
        String auditId = auditRepository.recordPending(
                operator, OpsCapabilities.FILTER_RULE, "FILTER_RULE", Long.toString(ruleId),
                "{\"ruleId\":" + ruleId + "}", reason);
        try {
            repository.deleteRule(ruleId);
            auditRepository.markCompleted(auditId, true, null);
        } catch (Exception ex) {
            auditRepository.markCompleted(auditId, false,
                    OpsErrorMapper.safeFailureSummary(ErrorCode.INTERNAL_ERROR, ex));
            throw new OpsApiException(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCode.INTERNAL_ERROR, ex);
        }
    }

    public Map<String, Object> publishSnapshot(String operator, String reason) {
        List<OpsFilterRuleDTO> enabledRules = repository.listRules().stream()
                .filter(OpsFilterRuleDTO::isEnabled)
                .toList();
        int regexCount = (int) enabledRules.stream()
                .filter(r -> r.getRuleType() == FilterRuleTypeEnum.REGEX.getCode())
                .count();
        if (regexCount > MAX_REGEX_RULES) {
            throw new OpsApiException(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_PARAM);
        }

        OpsFilterSnapshotDTO snapshot = new OpsFilterSnapshotDTO();
        snapshot.setUpdatedAtMs(System.currentTimeMillis());
        snapshot.setRules(enabledRules);

        String preJson = serializeQuietly(snapshot);
        if (preJson.getBytes(StandardCharsets.UTF_8).length > MAX_SNAPSHOT_BYTES) {
            throw new OpsApiException(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_PARAM);
        }

        String auditId = auditRepository.recordPending(
                operator, OpsCapabilities.FILTER_PUBLISH, "FILTER_SNAPSHOT", "global",
                "{\"ruleCount\":" + enabledRules.size() + ",\"regexCount\":" + regexCount + "}",
                reason);
        long version = repository.createPublishingVersion(
                enabledRules.size(), regexCount, preJson, operator, reason);
        snapshot.setVersion(version);
        String finalJson = serializeQuietly(snapshot);

        try {
            agentClient.putConsulKvIfEnabled(OpsConstants.CONSUL_KV_FILTER_CURRENT, finalJson);
            int appliedNodes = 0;
            for (NodeDiscoveryService.DiscoveredNode node : discoveryService.discoverNodes()) {
                if (!isFilterNode(node.module())) {
                    continue;
                }
                agentClient.applyFilterSnapshot(node, snapshot, operator, auditId);
                appliedNodes++;
            }
            repository.updatePublishStatus(version, PublishStatusEnum.PUBLISHED);
            auditRepository.markCompleted(auditId, true, null);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("version", version);
            result.put("ruleCount", enabledRules.size());
            result.put("regexCount", regexCount);
            result.put("appliedNodes", appliedNodes);
            return result;
        } catch (Exception ex) {
            repository.updatePublishStatus(version, PublishStatusEnum.FAILED);
            auditRepository.markCompleted(auditId, false,
                    OpsErrorMapper.safeFailureSummary(ErrorCode.SERVICE_UNAVAILABLE, ex));
            throw new OpsApiException(HttpStatus.BAD_GATEWAY, ErrorCode.SERVICE_UNAVAILABLE, ex);
        }
    }

    private static boolean isFilterNode(String module) {
        return "postoffice".equalsIgnoreCase(module)
                || "postmaster".equalsIgnoreCase(module)
                || "all".equalsIgnoreCase(module);
    }

    private String serializeQuietly(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "{}";
        }
    }
}
