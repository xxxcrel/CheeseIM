package com.cheeseocean.im.opscenter.config;

import com.cheeseocean.im.common.api.enums.PublishStatusEnum;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigVersionDTO;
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
 * 动态配置版本表 {@code cheeseim_ops.ops_runtime_config_version} 仓储。
 *
 * @author xxxcrel
 */
@Repository
public class OpsRuntimeConfigRepository {

    private final JdbcTemplate jdbcTemplate;
    private final Map<String, List<OpsRuntimeConfigVersionDTO>> memoryStore = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> memorySequences = new ConcurrentHashMap<>();

    @Autowired
    public OpsRuntimeConfigRepository(ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        this.jdbcTemplate = jdbcTemplateProvider == null ? null : jdbcTemplateProvider.getIfAvailable();
    }

    public OpsRuntimeConfigRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public synchronized OpsRuntimeConfigVersionDTO createPublishingVersion(
            String moduleKey,
            String snapshotJson,
            String diffJson,
            String operator,
            String reason) {
        long now = System.currentTimeMillis();
        String safeReason = reason == null || reason.isBlank() ? "动态配置发布" : reason;
        if (jdbcTemplate != null) {
            Long maxVer = jdbcTemplate.queryForObject(
                    "SELECT COALESCE(MAX(version), 0) FROM cheeseim_ops.ops_runtime_config_version WHERE module_key = ?",
                    Long.class,
                    moduleKey);
            long nextVersion = (maxVer == null ? 0L : maxVer) + 1L;
            jdbcTemplate.update(
                    "INSERT INTO cheeseim_ops.ops_runtime_config_version "
                            + "(module_key, version, snapshot_json, diff_json, status, operator_name, reason, created_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    moduleKey,
                    nextVersion,
                    snapshotJson,
                    diffJson,
                    PublishStatusEnum.PUBLISHING.getCode(),
                    operator,
                    safeReason,
                    now);
            return buildDto(moduleKey, nextVersion, snapshotJson, PublishStatusEnum.PUBLISHING.getCode(),
                    operator, safeReason, now, null);
        }
        long nextVersion = memorySequences.computeIfAbsent(moduleKey, k -> new AtomicLong(0L)).incrementAndGet();
        OpsRuntimeConfigVersionDTO dto = buildDto(
                moduleKey, nextVersion, snapshotJson, PublishStatusEnum.PUBLISHING.getCode(),
                operator, safeReason, now, null);
        memoryStore.computeIfAbsent(moduleKey, k -> new ArrayList<>()).add(dto);
        return dto;
    }

    public void updatePublishStatus(String moduleKey, long version, PublishStatusEnum status) {
        Long publishedAt = status == PublishStatusEnum.PUBLISHED ? System.currentTimeMillis() : null;
        if (jdbcTemplate != null) {
            jdbcTemplate.update(
                    "UPDATE cheeseim_ops.ops_runtime_config_version SET status = ?, published_at = ? "
                            + "WHERE module_key = ? AND version = ?",
                    status.getCode(),
                    publishedAt,
                    moduleKey,
                    version);
            return;
        }
        List<OpsRuntimeConfigVersionDTO> list = memoryStore.getOrDefault(moduleKey, List.of());
        for (OpsRuntimeConfigVersionDTO item : list) {
            if (item.getVersion() == version) {
                item.setPublishStatus(status.getCode());
                item.setPublishedAt(publishedAt);
                return;
            }
        }
    }

    public List<OpsRuntimeConfigVersionDTO> listVersions(String moduleKey, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        if (jdbcTemplate != null) {
            if (moduleKey == null || moduleKey.isBlank()) {
                return jdbcTemplate.query(
                        "SELECT module_key, version, snapshot_json, status, operator_name, reason, created_at, published_at "
                                + "FROM cheeseim_ops.ops_runtime_config_version ORDER BY created_at DESC LIMIT ?",
                        (rs, rowNum) -> buildDto(
                                rs.getString("module_key"),
                                rs.getLong("version"),
                                rs.getString("snapshot_json"),
                                rs.getInt("status"),
                                rs.getString("operator_name"),
                                rs.getString("reason"),
                                rs.getLong("created_at"),
                                rs.getObject("published_at") == null ? null : rs.getLong("published_at")),
                        safeLimit);
            }
            return jdbcTemplate.query(
                    "SELECT module_key, version, snapshot_json, status, operator_name, reason, created_at, published_at "
                            + "FROM cheeseim_ops.ops_runtime_config_version WHERE module_key = ? "
                            + "ORDER BY version DESC LIMIT ?",
                    (rs, rowNum) -> buildDto(
                            rs.getString("module_key"),
                            rs.getLong("version"),
                            rs.getString("snapshot_json"),
                            rs.getInt("status"),
                            rs.getString("operator_name"),
                            rs.getString("reason"),
                            rs.getLong("created_at"),
                            rs.getObject("published_at") == null ? null : rs.getLong("published_at")),
                    moduleKey,
                    safeLimit);
        }
        List<OpsRuntimeConfigVersionDTO> all = new ArrayList<>();
        if (moduleKey == null || moduleKey.isBlank()) {
            memoryStore.values().forEach(all::addAll);
        } else {
            all.addAll(memoryStore.getOrDefault(moduleKey, List.of()));
        }
        all.sort(Comparator.comparingLong(OpsRuntimeConfigVersionDTO::getCreatedAt).reversed());
        return all.size() <= safeLimit ? all : all.subList(0, safeLimit);
    }

    public OpsRuntimeConfigVersionDTO findVersion(String moduleKey, long version) {
        if (jdbcTemplate != null) {
            List<OpsRuntimeConfigVersionDTO> rows = jdbcTemplate.query(
                    "SELECT module_key, version, snapshot_json, status, operator_name, reason, created_at, published_at "
                            + "FROM cheeseim_ops.ops_runtime_config_version WHERE module_key = ? AND version = ?",
                    (rs, rowNum) -> buildDto(
                            rs.getString("module_key"),
                            rs.getLong("version"),
                            rs.getString("snapshot_json"),
                            rs.getInt("status"),
                            rs.getString("operator_name"),
                            rs.getString("reason"),
                            rs.getLong("created_at"),
                            rs.getObject("published_at") == null ? null : rs.getLong("published_at")),
                    moduleKey,
                    version);
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memoryStore.getOrDefault(moduleKey, List.of()).stream()
                .filter(v -> v.getVersion() == version)
                .findFirst()
                .orElse(null);
    }

    public int failStuckPublishing() {
        if (jdbcTemplate != null) {
            return jdbcTemplate.update(
                    "UPDATE cheeseim_ops.ops_runtime_config_version SET status = ? WHERE status = ?",
                    PublishStatusEnum.FAILED.getCode(),
                    PublishStatusEnum.PUBLISHING.getCode());
        }
        int count = 0;
        for (List<OpsRuntimeConfigVersionDTO> list : memoryStore.values()) {
            for (OpsRuntimeConfigVersionDTO item : list) {
                if (item.getPublishStatus() == PublishStatusEnum.PUBLISHING.getCode()) {
                    item.setPublishStatus(PublishStatusEnum.FAILED.getCode());
                    count++;
                }
            }
        }
        return count;
    }

    private static OpsRuntimeConfigVersionDTO buildDto(
            String moduleKey,
            long version,
            String snapshotJson,
            int status,
            String operatorName,
            String reason,
            long createdAt,
            Long publishedAt) {
        OpsRuntimeConfigVersionDTO dto = new OpsRuntimeConfigVersionDTO();
        dto.setModuleKey(moduleKey);
        dto.setVersion(version);
        dto.setSnapshotJson(snapshotJson);
        dto.setPublishStatus(status);
        dto.setOperatorName(operatorName);
        dto.setReason(reason);
        dto.setCreatedAt(createdAt);
        dto.setPublishedAt(publishedAt);
        return dto;
    }
}
