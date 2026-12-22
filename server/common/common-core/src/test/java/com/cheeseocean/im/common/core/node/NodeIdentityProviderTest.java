package com.cheeseocean.im.common.core.node;

import com.cheeseocean.im.common.api.enums.OpsModuleEnum;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.info.GitProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NodeIdentityProviderTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(NodeIdentityAutoConfiguration.class));

    @Test
    void usesExplicitNodeIdWhenConfigured() {
        NodeIdentityProvider provider = new NodeIdentityProvider(
                "gw-01", "cheese-im-postoffice", "prod", "1.0.0", "abc1234", "cluster", "cluster");
        assertEquals("gw-01", provider.getNodeId());
        assertEquals("gw-01", provider.getNodeId());
        assertEquals(OpsModuleEnum.POSTOFFICE, provider.getIdentity().module());
        assertEquals("prod", provider.getIdentity().clusterId());
    }

    @Test
    void generatesUniqueRandomSuffixOnSameHostWhenUnconfigured() {
        NodeIdentityProvider first = new NodeIdentityProvider(
                null, "cheese-im-postbook", "default", "1.0.0", "sha1", "standalone", "standalone");
        NodeIdentityProvider second = new NodeIdentityProvider(
                "", "cheese-im-postbook", "default", "1.0.0", "sha1", "standalone", "standalone");
        assertNotNull(first.getNodeId());
        assertFalse(first.getNodeId().isBlank());
        assertTrue(first.getNodeId().matches("[a-z0-9-]+-[a-z0-9]{6}"));
        assertNotEquals(first.getNodeId(), second.getNodeId());
        assertEquals(OpsModuleEnum.POSTBOOK, first.getIdentity().module());
    }

    @Test
    void rejectsMissingNodeIdForPostOfficeInClusterProfile() {
        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> new NodeIdentityProvider(
                " ", "cheese-im-postoffice", "default", "1.0.0", "sha1", "postoffice, cluster", ""));
        assertTrue(exception.getMessage().contains("CHEESEIM_NODE_ID"));
    }

    @Test
    void rejectsMissingNodeIdForPostOfficeInClusterRuntimeMode() {
        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> new NodeIdentityProvider(
                " ", "cheese-im-postoffice", "default", "1.0.0", "sha1", "postoffice", " cluster "));
        assertTrue(exception.getMessage().contains("CHEESEIM_NODE_ID"));
    }

    @Test
    void autoConfigurationRegistersNodeIdentityWithBuildAndGitMetadata() {
        Properties buildProps = new Properties();
        buildProps.setProperty("version", "2.3.4");
        Properties gitProps = new Properties();
        gitProps.setProperty("commit.id", "1234567890abcdef");

        contextRunner
                .withPropertyValues(
                        "cheeseim.node.id=gw-auto-01",
                        "spring.application.name=cheese-im-postoffice",
                        "cheeseim.cluster.id=cn-east")
                .withBean(BuildProperties.class, () -> new BuildProperties(buildProps))
                .withBean(GitProperties.class, () -> new GitProperties(gitProps))
                .run(context -> {
                    NodeIdentityProvider provider = context.getBean(NodeIdentityProvider.class);
                    assertEquals("gw-auto-01", provider.getNodeId());
                    assertEquals(OpsModuleEnum.POSTOFFICE, provider.getIdentity().module());
                    assertEquals("cn-east", provider.getIdentity().clusterId());
                    assertEquals("2.3.4", provider.getIdentity().version());
                    assertEquals("1234567", provider.getIdentity().gitSha());
                });
    }
}
