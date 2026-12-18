package com.cheeseocean.im.infra.ops;

import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.ops.OpsConnectionSummaryProvider;
import com.cheeseocean.im.common.core.ops.OpsDiagnosticsProvider;
import com.cheeseocean.im.common.core.queue.QueueListenerControl;
import com.cheeseocean.im.infra.ops.config.RuntimeTunableRegistry;
import com.cheeseocean.im.infra.ops.filter.ContentFilterEngine;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.autoconfigure.web.ManagementContextConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 挂载于 Spring Boot 管理上下文的 {@code /ops/**} 控制器装配，确保只暴露在管理端口。
 *
 * @author xxxcrel
 */
@ManagementContextConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean({NodeIdentityProvider.class, OpsLogLevelManager.class})
@ConditionalOnProperty(prefix = "cheeseim.ops.agent", name = "enabled", havingValue = "true", matchIfMissing = true)
public class OpsAgentManagementConfiguration {

    @Bean
    public OpsAgentEndpointController opsAgentEndpointController(
            NodeIdentityProvider identityProvider,
            OpsLogLevelManager logLevelManager,
            ObjectProvider<LifecycleController> lifecycleControllerProvider,
            ObjectProvider<QueueListenerControl> queueListenerControlProvider,
            ObjectProvider<ApplicationAvailability> availabilityProvider,
            ObjectProvider<OpsConnectionSummaryProvider> connectionSummaryProvider,
            ObjectProvider<RuntimeTunableRegistry> runtimeTunableRegistryProvider,
            ObjectProvider<ContentFilterEngine> contentFilterEngineProvider,
            ObjectProvider<OpsDiagnosticsProvider> diagnosticsProviders,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            Environment environment) {
        return new OpsAgentEndpointController(
                identityProvider,
                logLevelManager,
                lifecycleControllerProvider,
                queueListenerControlProvider,
                availabilityProvider,
                connectionSummaryProvider,
                runtimeTunableRegistryProvider,
                contentFilterEngineProvider,
                diagnosticsProviders,
                redisTemplateProvider,
                environment);
    }
}
