package com.cheeseocean.im.common.core.node;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.info.GitProperties;
import org.springframework.context.annotation.Bean;

/**
 * 全服务统一的节点身份自动装配，为各业务模块与 {@code ops-agent} 提供单一 {@link NodeIdentityProvider}。
 *
 * @author xxxcrel
 */
@AutoConfiguration
public class NodeIdentityAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(NodeIdentityProvider.class)
    public NodeIdentityProvider nodeIdentityProvider(
            @Value("${cheeseim.node.id:}") String globalNodeId,
            @Value("${spring.application.name:cheese-im-all-in-one}") String applicationName,
            @Value("${cheeseim.cluster.id:default}") String clusterId,
            @Value("${spring.profiles.active:}") String activeProfiles,
            @Value("${cheeseim.runtime.mode:}") String runtimeMode,
            ObjectProvider<BuildProperties> buildPropertiesProvider,
            ObjectProvider<GitProperties> gitPropertiesProvider) {
        BuildProperties buildProperties = buildPropertiesProvider.getIfAvailable();
        GitProperties gitProperties = gitPropertiesProvider.getIfAvailable();
        String version = buildProperties != null ? buildProperties.getVersion() : "dev";
        String gitSha = gitProperties != null ? gitProperties.getShortCommitId() : "unknown";
        return new NodeIdentityProvider(
                globalNodeId,
                applicationName,
                clusterId,
                version,
                gitSha,
                activeProfiles,
                runtimeMode);
    }
}
