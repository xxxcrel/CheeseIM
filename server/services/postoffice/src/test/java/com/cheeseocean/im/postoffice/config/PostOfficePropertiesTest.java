package com.cheeseocean.im.postoffice.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @author xxxcrel
 */
class PostOfficePropertiesTest {

    @Test
    void actualWorkerThreadsShouldDefaultToTwiceAvailableProcessors() {
        PostOfficeProperties.TcpConfig config = new PostOfficeProperties.TcpConfig();

        config.setWorkerThreads(0);

        assertEquals(Runtime.getRuntime().availableProcessors() * 2, config.getActualWorkerThreads());
    }

    @Test
    void actualWorkerThreadsShouldRespectExplicitValue() {
        PostOfficeProperties.WebSocketConfig config = new PostOfficeProperties.WebSocketConfig();

        config.setWorkerThreads(12);

        assertEquals(12, config.getActualWorkerThreads());
    }

    @Test
    void connectionCleanupDefaultsShouldCapThreadsAndConfigureBatching() {
        PostOfficeProperties.ConnectionConfig config = new PostOfficeProperties.ConnectionConfig();

        int expectedThreads = Math.min(4, Math.max(2, Runtime.getRuntime().availableProcessors() / 4));
        assertEquals(expectedThreads, config.getActualCleanupThreads());
        assertEquals(120_000, config.getCleanupQueueCapacity());
        assertEquals(500, config.getCleanupBatchSize());
        assertEquals(15L, config.getCleanupLingerMs());

        config.setCleanupThreads(3);
        assertEquals(3, config.getActualCleanupThreads());
    }

    @Test
    void businessSendPrepareDefaultsShouldBoundQueueAndWaitDeadline() {
        PostOfficeProperties.BusinessConfig config = new PostOfficeProperties.BusinessConfig();

        assertEquals(8_000, config.getSendPrepareQueueCapacity());
        assertEquals(1_500L, config.getSendPrepareMaxWaitMs());

        config.setSendPrepareQueueCapacity(4_096);
        config.setSendPrepareMaxWaitMs(500L);
        assertEquals(4_096, config.getSendPrepareQueueCapacity());
        assertEquals(500L, config.getSendPrepareMaxWaitMs());
    }

    @Test
    void statusBatchAndInflightStatusDefaultsShouldBeBounded() {
        PostOfficeProperties properties = new PostOfficeProperties();
        PostOfficeProperties.BusinessConfig business = properties.getBusiness();
        PostOfficeProperties.MessageLimitsConfig limits = properties.getMessageLimits();

        assertEquals(true, business.isStatusBatchEnabled());
        assertEquals(256, business.getStatusBatchSize());
        assertEquals(8L, business.getStatusBatchLingerMs());
        assertEquals(8_000, business.getStatusBatchQueueCapacity());
        assertEquals(16, business.getStatusBatchMaxInflight());
        assertEquals(1_500L, business.getStatusBatchMaxWaitMs());
        assertEquals(32, limits.getMaxInflightStatusPerConn());
    }

    @Test
    void permissionBatchDefaultsShouldBeBounded() {
        PostOfficeProperties properties = new PostOfficeProperties();
        PostOfficeProperties.BusinessConfig business = properties.getBusiness();

        assertEquals(true, business.isPermissionBatchEnabled());
        assertEquals(128, business.getPermissionBatchSize());
        assertEquals(4L, business.getPermissionBatchLingerMs());
        assertEquals(8_000, business.getPermissionBatchQueueCapacity());
        assertEquals(16, business.getPermissionBatchMaxInflight());
        assertEquals(1_500L, business.getPermissionBatchMaxWaitMs());
    }
}
