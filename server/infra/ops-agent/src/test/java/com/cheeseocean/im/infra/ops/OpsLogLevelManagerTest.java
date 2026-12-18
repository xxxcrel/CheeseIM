package com.cheeseocean.im.infra.ops;

import com.cheeseocean.im.common.ops.dto.OpsLogLevelResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggerConfiguration;
import org.springframework.boot.logging.LoggingSystem;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OpsLogLevelManagerTest {

    @Test
    void appliesTemporaryLevelAndPreservesOriginalBaselineAcrossUpdates() {
        LoggingSystem loggingSystem = mock(LoggingSystem.class);
        when(loggingSystem.getLoggerConfiguration("postoffice"))
                .thenReturn(new LoggerConfiguration("postoffice", LogLevel.INFO, LogLevel.INFO));

        OpsLogLevelManager manager = new OpsLogLevelManager(loggingSystem, "gw-1");
        try {
            OpsLogLevelResponse first = manager.applyTemporaryLevel("postoffice", "DEBUG", 120, "alice");
            assertEquals("INFO", first.getPreviousLevel());
            assertEquals("DEBUG", first.getAppliedLevel());
            assertTrue(first.getExpiresAtMs() > System.currentTimeMillis());
            verify(loggingSystem).setLogLevel("postoffice", LogLevel.DEBUG);

            OpsLogLevelResponse second = manager.applyTemporaryLevel("postoffice", "TRACE", 300, "alice");
            assertEquals("INFO", second.getPreviousLevel());
            assertEquals("TRACE", second.getAppliedLevel());
            assertEquals("TRACE", manager.snapshotActiveOverrides().get("postoffice"));
        } finally {
            manager.destroy();
        }
    }
}
