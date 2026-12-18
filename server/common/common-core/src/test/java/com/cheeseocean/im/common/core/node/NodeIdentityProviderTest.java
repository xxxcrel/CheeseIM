package com.cheeseocean.im.common.core.node;

import com.cheeseocean.im.common.api.enums.OpsModuleEnum;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NodeIdentityProviderTest {

    @Test
    void usesExplicitNodeIdWhenConfigured() {
        NodeIdentityProvider provider = new NodeIdentityProvider(
                "gw-01", "", "cheese-im-postoffice", "prod", "1.0.0", "abc1234", "cluster", "cluster");
        assertEquals("gw-01", provider.getNodeId());
        assertEquals(OpsModuleEnum.POSTOFFICE, provider.getIdentity().module());
        assertEquals("prod", provider.getIdentity().clusterId());
    }

    @Test
    void generatesUniqueRandomSuffixOnSameHostWhenUnconfigured() {
        NodeIdentityProvider first = new NodeIdentityProvider(
                "", "", "cheese-im-postbook", "default", "1.0.0", "sha1", "standalone", "standalone");
        NodeIdentityProvider second = new NodeIdentityProvider(
                "", "", "cheese-im-postbook", "default", "1.0.0", "sha1", "standalone", "standalone");
        assertNotEquals(first.getNodeId(), second.getNodeId());
        assertTrue(first.getNodeId().contains("-"));
        assertEquals(OpsModuleEnum.POSTBOOK, first.getIdentity().module());
    }

    @Test
    void rejectsMissingNodeIdForPostofficeInClusterMode() {
        assertThrows(IllegalStateException.class, () -> new NodeIdentityProvider(
                " ", " ", "cheese-im-postoffice", "default", "1.0.0", "sha1", "postoffice,cluster", "cluster"));
    }
}
