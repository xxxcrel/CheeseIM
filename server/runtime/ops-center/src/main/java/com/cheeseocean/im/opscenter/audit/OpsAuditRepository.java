package com.cheeseocean.im.opscenter.audit;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.ops.dto.OpsAuditLogDTO;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

/**
 * 运维写操作强审计仓储，基于 Spring {@link JdbcClient} 读写 {@code cheeseim_ops.ops_audit_log}。
 *
 * <p>严格执行“先写 {@code PENDING}，再执行操作，最后回填 {@code SUCCEEDED/FAILED}”；
 * 若本地纯联调环境未装配 {@link JdbcClient}，自动降级至有界内存队列（上限 1000 条）。</p>
 *
 * @author xxxcrel
 */
@Repository
public class OpsAuditRepository {

    public static final int STATUS_PENDING = 1;
    public static final int STATUS_SUCCEEDED = 2;
    public static final int STATUS_FAILED = 3;

    private static final int MEMORY_CAP = 1000;

    private final JdbcClient jdbcClient;
    private final Deque<OpsAuditLogDTO> memoryFallback = new ArrayDeque<>();

    public OpsAuditRepository(ObjectProvider<JdbcClient> jdbcClientProvider) {
        this.jdbcClient = jdbcClientProvider.getIfAvailable();
    }

    /**
     * 执行写操作前先落库一条 {@code PENDING} 审计记录并返回 {@code auditId}。
     */
    public String recordPending(
            String operatorName,
            String capability,
            String targetType,
            String targetId,
            String paramsJson,
            String reason) {
        String auditId = "aud-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        long now = System.currentTimeMillis();
        String safeOperator = (operatorName == null || operatorName.isBlank()) ? "dev" : operatorName.trim();
        String safeParams = paramsJson == null ? "{}" : paramsJson;

        if (jdbcClient != null) {
            jdbcClient.sql("""
                    INSERT INTO cheeseim_ops.ops_audit_log (
                        audit_id, operator_name, capability, target_type, target_id,
                        params_json, reason, status, created_at
                    ) VALUES (
                        :auditId, :operatorName, :capability, :targetType, :targetId,
                        :paramsJson, :reason, :status, :createdAt
                    )
                    """)
                    .param("auditId", auditId)
                    .param("operatorName", safeOperator)
                    .param("capability", capability)
                    .param("targetType", targetType)
                    .param("targetId", targetId)
                    .param("paramsJson", safeParams)
                    .param("reason", reason)
                    .param("status", STATUS_PENDING)
                    .param("createdAt", now)
                    .update();
            return auditId;
        }

        OpsAuditLogDTO dto = new OpsAuditLogDTO();
        dto.setAuditId(auditId);
        dto.setOperatorName(safeOperator);
        dto.setCapability(capability);
        dto.setTargetType(targetType);
        dto.setTargetId(targetId);
        dto.setParamsJson(safeParams);
        dto.setReason(reason);
        dto.setStatus(STATUS_PENDING);
        dto.setCreatedAt(now);
        synchronized (memoryFallback) {
            memoryFallback.addFirst(dto);
            while (memoryFallback.size() > MEMORY_CAP) {
                memoryFallback.removeLast();
            }
        }
        return auditId;
    }

    public void markCompleted(String auditId, boolean succeeded, String errorMessage) {
        long now = System.currentTimeMillis();
        int status = succeeded ? STATUS_SUCCEEDED : STATUS_FAILED;
        String truncatedError = errorMessage != null && errorMessage.length() > 500
                ? errorMessage.substring(0, 500)
                : errorMessage;

        if (jdbcClient != null) {
            jdbcClient.sql("""
                    UPDATE cheeseim_ops.ops_audit_log
                       SET status = :status,
                           error_message = :errorMessage,
                           completed_at = :completedAt
                     WHERE audit_id = :auditId
                    """)
                    .param("status", status)
                    .param("errorMessage", truncatedError)
                    .param("completedAt", now)
                    .param("auditId", auditId)
                    .update();
            return;
        }

        synchronized (memoryFallback) {
            for (OpsAuditLogDTO item : memoryFallback) {
                if (auditId.equals(item.getAuditId())) {
                    item.setStatus(status);
                    item.setErrorMessage(truncatedError);
                    item.setCompletedAt(now);
                    break;
                }
            }
        }
        CommonLoggers.OPS.info("Ops audit completed (in-memory): auditId={}, status={}", auditId, status);
    }

    public List<OpsAuditLogDTO> listRecent(int limit) {
        int clamped = Math.max(1, Math.min(200, limit));
        if (jdbcClient != null) {
            return jdbcClient.sql("""
                    SELECT audit_id, operator_name, capability, target_type, target_id,
                           params_json, reason, status, error_message, created_at, completed_at
                      FROM cheeseim_ops.ops_audit_log
                     ORDER BY created_at DESC
                     LIMIT :limit
                    """)
                    .param("limit", clamped)
                    .query((rs, rowNum) -> {
                        OpsAuditLogDTO dto = new OpsAuditLogDTO();
                        dto.setAuditId(rs.getString("audit_id"));
                        dto.setOperatorName(rs.getString("operator_name"));
                        dto.setCapability(rs.getString("capability"));
                        dto.setTargetType(rs.getString("target_type"));
                        dto.setTargetId(rs.getString("target_id"));
                        dto.setParamsJson(rs.getString("params_json"));
                        dto.setReason(rs.getString("reason"));
                        dto.setStatus(rs.getInt("status"));
                        dto.setErrorMessage(rs.getString("error_message"));
                        dto.setCreatedAt(rs.getLong("created_at"));
                        long completed = rs.getLong("completed_at");
                        dto.setCompletedAt(rs.wasNull() ? null : completed);
                        return dto;
                    })
                    .list();
        }

        synchronized (memoryFallback) {
            List<OpsAuditLogDTO> out = new ArrayList<>(Math.min(clamped, memoryFallback.size()));
            for (OpsAuditLogDTO item : memoryFallback) {
                out.add(item);
                if (out.size() >= clamped) {
                    break;
                }
            }
            return out;
        }
    }
}
