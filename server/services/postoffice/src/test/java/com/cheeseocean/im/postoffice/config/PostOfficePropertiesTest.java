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
}
