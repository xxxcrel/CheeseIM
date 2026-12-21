package com.cheeseocean.im.postoffice.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 单元测试覆盖 {@link NodeIdentityProvider} 的节点 ID 生成逻辑。
 *
 * @author xxxcrel
 */
class NodeIdentityProviderTest {

    @Test
    void shouldUseConfiguredNodeIdWhenSet() {
        NodeIdentityProvider provider = provider("my-custom-node", "cluster", "");
        assertEquals("my-custom-node", provider.getNodeId());
    }

    @Test
    void shouldGenerateHostnameWithRandomSuffixWhenConfiguredIdIsNull() {
        NodeIdentityProvider first = provider(null, "all", "");
        NodeIdentityProvider second = provider(null, "all", "");
        String nodeId = first.getNodeId();
        assertNotNull(nodeId);
        assertFalse(nodeId.isBlank());
        assertTrue(nodeId.matches("[a-z0-9-]+-[a-z0-9]{6}"));
        assertNotEquals(first.getNodeId(), second.getNodeId());
    }

    @Test
    void shouldGenerateUuidWhenConfiguredIdIsBlank() {
        NodeIdentityProvider provider = provider("", "postoffice", "");
        String nodeId = provider.getNodeId();
        assertNotNull(nodeId);
        assertFalse(nodeId.isBlank());
    }

    @Test
    void shouldReturnConsistentNodeId() {
        NodeIdentityProvider provider = provider("consistent-node", "postoffice,cluster", "");
        assertEquals(provider.getNodeId(), provider.getNodeId());
        assertEquals(provider.getNodeId(), provider.getNodeId());
    }

    @Test
    void shouldRejectRandomNodeIdInClusterProfile() {
        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> provider(" ", "postoffice, cluster", ""));

        assertTrue(exception.getMessage().contains("CHEESEIM_NODE_ID"));
    }

    @Test
    void shouldRejectRandomNodeIdInClusterRuntimeMode() {
        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> provider(" ", "postoffice", " cluster "));

        assertTrue(exception.getMessage().contains("CHEESEIM_NODE_ID"));
    }

    private static NodeIdentityProvider provider(String configuredNodeId, String activeProfiles, String runtimeMode) {
        return new NodeIdentityProvider(
                configuredNodeId,
                "cheese-im-postoffice",
                "default",
                activeProfiles,
                runtimeMode);
    }
}
