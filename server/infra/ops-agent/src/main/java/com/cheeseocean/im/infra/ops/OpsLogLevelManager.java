package com.cheeseocean.im.infra.ops;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.ops.dto.OpsLogLevelResponse;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggerConfiguration;
import org.springframework.boot.logging.LoggingSystem;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 节点本地临时日志级别管理器，支持按 TTL 自动回滚至修改前基线级别。
 *
 * @author xxxcrel
 */
public class OpsLogLevelManager implements DisposableBean {

    private final LoggingSystem loggingSystem;
    private final String nodeId;
    private final ScheduledExecutorService scheduler;
    private final Map<String, ActiveOverride> activeOverrides = new ConcurrentHashMap<>();

    public OpsLogLevelManager(LoggingSystem loggingSystem, String nodeId) {
        this.loggingSystem = loggingSystem;
        this.nodeId = nodeId;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ops-log-level-ttl");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * 幂等调整指定 logger 级别，并在 {@code ttlSeconds} 到期后自动恢复原始基线级别。
     */
    public synchronized OpsLogLevelResponse applyTemporaryLevel(
            String loggerName,
            String levelText,
            int ttlSeconds,
            String operator) {
        if (loggerName == null || loggerName.isBlank()) {
            throw new IllegalArgumentException("loggerName must not be blank");
        }
        int clampedTtl = Math.max(60, Math.min(3600, ttlSeconds));
        LogLevel targetLevel = LogLevel.valueOf(levelText.trim().toUpperCase(Locale.ROOT));
        String normalizedLogger = loggerName.trim();

        ActiveOverride existing = activeOverrides.get(normalizedLogger);
        LogLevel baselineLevel;
        if (existing != null) {
            baselineLevel = existing.baselineLevel();
            existing.revertFuture().cancel(false);
        } else {
            LoggerConfiguration current = loggingSystem.getLoggerConfiguration(normalizedLogger);
            baselineLevel = current == null ? null : current.getConfiguredLevel();
        }

        loggingSystem.setLogLevel(normalizedLogger, targetLevel);
        long expiresAtMs = System.currentTimeMillis() + clampedTtl * 1000L;
        ScheduledFuture<?> future = scheduler.schedule(
                () -> revert(normalizedLogger, baselineLevel),
                clampedTtl,
                TimeUnit.SECONDS);
        activeOverrides.put(normalizedLogger, new ActiveOverride(baselineLevel, targetLevel, expiresAtMs, future));

        CommonLoggers.OPS.info(
                "Temporary log level applied: nodeId={}, logger={}, level={}, ttlSeconds={}, operator={}",
                nodeId, normalizedLogger, targetLevel, clampedTtl, operator);

        OpsLogLevelResponse response = new OpsLogLevelResponse();
        response.setNodeId(nodeId);
        response.setLoggerName(normalizedLogger);
        response.setPreviousLevel(baselineLevel == null ? "INHERITED" : baselineLevel.name());
        response.setAppliedLevel(targetLevel.name());
        response.setExpiresAtMs(expiresAtMs);
        return response;
    }

    public Map<String, String> snapshotActiveOverrides() {
        Map<String, String> snapshot = new LinkedHashMap<>();
        activeOverrides.forEach((loggerName, override) ->
                snapshot.put(loggerName, override.appliedLevel().name()));
        return snapshot;
    }

    private synchronized void revert(String loggerName, LogLevel baselineLevel) {
        ActiveOverride removed = activeOverrides.remove(loggerName);
        if (removed == null) {
            return;
        }
        loggingSystem.setLogLevel(loggerName, baselineLevel);
        CommonLoggers.OPS.info(
                "Temporary log level reverted: nodeId={}, logger={}, restoredLevel={}",
                nodeId, loggerName, baselineLevel == null ? "INHERITED" : baselineLevel.name());
    }

    @Override
    public void destroy() {
        scheduler.shutdownNow();
    }

    private record ActiveOverride(
            LogLevel baselineLevel,
            LogLevel appliedLevel,
            long expiresAtMs,
            ScheduledFuture<?> revertFuture) {
    }
}
