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
            @Value("${cheeseim.node.id:}") String globalNodeId,
            @Value("${cheeseim.postoffice.node-id:}") String configuredId,
            @Value("${spring.application.name:cheese-im-postoffice}") String applicationName,
            @Value("${cheeseim.cluster.id:default}") String clusterId,
            @Value("${spring.profiles.active:}") String activeProfiles,
            @Value("${cheeseim.runtime.mode:}") String runtimeMode) {
        super(globalNodeId, configuredId, applicationName, clusterId, "dev", "unknown", activeProfiles, runtimeMode);
    }

    /**
     * 单元测试兼容构造器。
     */
    public NodeIdentityProvider(String configuredId, String activeProfiles, String runtimeMode) {
        super(null, configuredId, "cheese-im-postoffice", "default", "dev", "unknown", activeProfiles, runtimeMode);
    }

    /**
     * 纯单元测试兼容入口。
     */
    public NodeIdentityProvider(String configuredId) {
        this(configuredId, "", "");
    }

    NodeIdentityProvider(String configuredId, String activeProfiles) {
        this(configuredId, activeProfiles, "");
    }
}
