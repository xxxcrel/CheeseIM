package com.cheeseocean.im.postoffice.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @author xxxcrel
 */
class ServerPropertiesTest {

    @Test
    void actualWorkerThreadsShouldDefaultToTwiceAvailableProcessors() {
        ServerProperties.TcpConfig config = new ServerProperties.TcpConfig();

        config.setWorkerThreads(0);

        assertEquals(Runtime.getRuntime().availableProcessors() * 2, config.getActualWorkerThreads());
    }

    @Test
    void actualWorkerThreadsShouldRespectExplicitValue() {
        ServerProperties.WebSocketConfig config = new ServerProperties.WebSocketConfig();

        config.setWorkerThreads(12);

        assertEquals(12, config.getActualWorkerThreads());
    }

    @Test
    void connectionCleanupDefaultsShouldCapThreadsAndConfigureBatching() {
        ServerProperties.ConnectionConfig config = new ServerProperties.ConnectionConfig();

        int expectedThreads = Math.min(4, Math.max(2, Runtime.getRuntime().availableProcessors() / 4));
        assertEquals(expectedThreads, config.getActualCleanupThreads());
        assertEquals(120_000, config.getCleanupQueueCapacity());
        assertEquals(500, config.getCleanupBatchSize());
        assertEquals(15L, config.getCleanupLingerMs());

        config.setCleanupThreads(3);
        assertEquals(3, config.getActualCleanupThreads());
    }
}
