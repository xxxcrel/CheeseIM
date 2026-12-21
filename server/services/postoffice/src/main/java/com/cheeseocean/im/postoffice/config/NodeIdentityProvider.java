package com.cheeseocean.im.postoffice.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * {@code postoffice} 节点身份适配器，委托至 {@code common-core} 统一的
 * {@link com.cheeseocean.im.common.core.node.NodeIdentityProvider}。
 *
 * @author xxxcrel
 */
@Component
public class NodeIdentityProvider extends com.cheeseocean.im.common.core.node.NodeIdentityProvider {

    @Autowired
    public NodeIdentityProvider(
            @Value("${cheeseim.node.id:}") String configuredNodeId,
            @Value("${spring.application.name:cheese-im-postoffice}") String applicationName,
            @Value("${cheeseim.cluster.id:default}") String clusterId,
            @Value("${spring.profiles.active:}") String activeProfiles,
            @Value("${cheeseim.runtime.mode:}") String runtimeMode) {
        super(configuredNodeId, applicationName, clusterId, "dev", "unknown", activeProfiles, runtimeMode);
    }
}
