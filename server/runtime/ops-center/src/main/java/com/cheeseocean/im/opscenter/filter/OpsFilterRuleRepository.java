package com.cheeseocean.im.opscenter.filter;


import com.cheeseocean.im.common.api.enums.PublishStatusEnum;
import com.cheeseocean.im.common.ops.dto.OpsFilterRuleDTO;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 内容过滤规则与快照发布版本表仓储。
 *
 * @author xxxcrel
 */
@Repository
public class OpsFilterRuleRepository {

    private final JdbcTemplate jdbcTemplate;
    private final Map<Long, OpsFilterRuleDTO> memoryRules = new ConcurrentHashMap<>();
    private final AtomicLong memoryRuleIdSeq = new AtomicLong(1000L);
    private final AtomicLong memoryVersionSeq = new AtomicLong(0L);

    @Autowired
    public OpsFilterRuleRepository(ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        this.jdbcTemplate = jdbcTemplateProvider == null ? null : jdbcTemplateProvider.getIfAvailable();
    }

    public OpsFilterRuleRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<OpsFilterRuleDTO> listRules() {
        if (jdbcTemplate != null) {
            return jdbcTemplate.query(
                    "SELECT rule_id, match_type, pattern, action, scope_value, enabled, operator_name, updated_at "
                            + "FROM cheeseim_ops.ops_filter_rule ORDER BY updated_at DESC",
                    (rs, rowNum) -> {
                        OpsFilterRuleDTO dto = new OpsFilterRuleDTO();
                        dto.setRuleId(Long.parseLong(rs.getString("rule_id")));
                        dto.setRuleType(rs.getInt("match_type"));
                        dto.setPattern(rs.getString("pattern"));
                        dto.setAction(rs.getInt("action"));
                        dto.setRuleName(rs.getString("scope_value"));
                        dto.setEnabled(rs.getBoolean("enabled"));
                        dto.setUpdatedBy(rs.getString("operator_name"));
                        dto.setUpdatedAt(rs.getLong("updated_at"));
                        return dto;
                    });
        }
        List<OpsFilterRuleDTO> out = new ArrayList<>(memoryRules.values());
        out.sort(Comparator.comparingLong(OpsFilterRuleDTO::getUpdatedAt).reversed());
        return out;
    }

    public synchronized OpsFilterRuleDTO saveRule(OpsFilterRuleDTO rule, String operator) {
        long now = System.currentTimeMillis();
        long ruleId = rule.getRuleId() != null && rule.getRuleId() > 0
                ? rule.getRuleId()
                : nextRuleId();
        String ruleName = rule.getRuleName() == null ? "" : rule.getRuleName().trim();
        if (jdbcTemplate != null) {
            int updated = jdbcTemplate.update(
                    "UPDATE cheeseim_ops.ops_filter_rule "
                            + "SET match_type = ?, pattern = ?, action = ?, scope_value = ?, enabled = ?, "
                            + "operator_name = ?, updated_at = ? WHERE rule_id = ?",
                    rule.getRuleType(),
                    rule.getPattern(),
                    rule.getAction(),
                    ruleName,
                    rule.isEnabled(),
                    operator,
                    now,
                    Long.toString(ruleId));
            if (updated == 0) {
                jdbcTemplate.update(
                        "INSERT INTO cheeseim_ops.ops_filter_rule "
                                + "(rule_id, match_type, pattern, action, scope_type, scope_value, enabled, operator_name, updated_at) "
                                + "VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?)",
                        Long.toString(ruleId),
                        rule.getRuleType(),
                        rule.getPattern(),
                        rule.getAction(),
                        ruleName,
                        rule.isEnabled(),
                        operator,
                        now);
            }
        } else {
            OpsFilterRuleDTO copy = new OpsFilterRuleDTO();
            copy.setRuleId(ruleId);
            copy.setRuleName(ruleName);
            copy.setRuleType(rule.getRuleType());
            copy.setPattern(rule.getPattern());
            copy.setAction(rule.getAction());
            copy.setEnabled(rule.isEnabled());
            copy.setUpdatedBy(operator);
            copy.setUpdatedAt(now);
            memoryRules.put(ruleId, copy);
        }
        rule.setRuleId(ruleId);
        rule.setRuleName(ruleName);
        rule.setUpdatedBy(operator);
        rule.setUpdatedAt(now);
        return rule;
    }

    public void deleteRule(long ruleId) {
        if (jdbcTemplate != null) {
            jdbcTemplate.update(
                    "DELETE FROM cheeseim_ops.ops_filter_rule WHERE rule_id = ?",
                    Long.toString(ruleId));
            return;
        }
        memoryRules.remove(ruleId);
    }

    public synchronized long createPublishingVersion(
            int ruleCount,
            int regexCount,
            String snapshotJson,
            String operator,
            String reason) {
        long now = System.currentTimeMillis();
        String safeReason = reason == null || reason.isBlank() ? "发布内容过滤规则快照" : reason;
        if (jdbcTemplate != null) {
            Long maxVer = jdbcTemplate.queryForObject(
                    "SELECT COALESCE(MAX(version), 0) FROM cheeseim_ops.ops_filter_rule_version",
                    Long.class);
            long nextVer = (maxVer == null ? 0L : maxVer) + 1L;
            jdbcTemplate.update(
                    "INSERT INTO cheeseim_ops.ops_filter_rule_version "
                            + "(version, rule_count, regex_count, snapshot_json, status, operator_name, reason, created_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    nextVer,
                    ruleCount,
                    regexCount,
                    snapshotJson,
                    PublishStatusEnum.PUBLISHING.getCode(),
                    operator,
                    safeReason,
                    now);
            return nextVer;
        }
        return memoryVersionSeq.incrementAndGet();
    }

    public void updatePublishStatus(long version, PublishStatusEnum status) {
        if (jdbcTemplate == null) {
            return;
        }
        Long publishedAt = status == PublishStatusEnum.PUBLISHED ? System.currentTimeMillis() : null;
        jdbcTemplate.update(
                "UPDATE cheeseim_ops.ops_filter_rule_version SET status = ?, published_at = ? WHERE version = ?",
                status.getCode(),
                publishedAt,
                version);
    }

    private long nextRuleId() {
        if (jdbcTemplate == null) {
            return memoryRuleIdSeq.incrementAndGet();
        }
        return System.currentTimeMillis() * 1000L + (memoryRuleIdSeq.incrementAndGet() % 1000L);
    }
}
