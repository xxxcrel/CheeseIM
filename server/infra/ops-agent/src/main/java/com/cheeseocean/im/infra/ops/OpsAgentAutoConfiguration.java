package com.cheeseocean.im.infra.ops;

import com.cheeseocean.im.common.core.node.DrainParticipant;
import com.cheeseocean.im.common.core.node.NodeIdentityAutoConfiguration;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.ops.OpsConnectionSummaryProvider;
import com.cheeseocean.im.common.core.ops.OpsDiagnosticsProvider;
import com.cheeseocean.im.common.core.queue.QueueListenerControl;
import com.cheeseocean.im.common.core.send.MessageContentFilter;
import com.cheeseocean.im.infra.ops.config.ConsulRuntimeSyncPoller;
import com.cheeseocean.im.infra.ops.config.OpsEmergencyProperties;
import com.cheeseocean.im.infra.ops.config.RuntimeTunableRegistry;
import com.cheeseocean.im.infra.ops.filter.ContentFilterEngine;
import com.cheeseocean.im.infra.ops.filter.OpsFilterProperties;
import com.cheeseocean.im.infra.ops.netty.NettyOpsHttpHandler;
import com.cheeseocean.im.infra.ops.netty.NettyOpsManagementServer;
import com.cheeseocean.im.infra.ops.netty.OpsPrometheusScraper;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.info.InfoEndpoint;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnNotWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.client.RestClient;

import java.util.concurrent.ExecutorService;

/**
 * {@code ops-agent} 自动装配：基于 {@code common-core} 提供的 {@link NodeIdentityProvider}，
 * 注册临时日志调级管理器、生命周期排空控制器、Consul 静态存活目录注册器，
 * 并在非 Web 服务中通过轻量 Netty 管理服务器暴露 {@code /ops/**} 与 Actuator 探针/指标端点。
 *
 * @author xxxcrel
 */
@AutoConfiguration(after = NodeIdentityAutoConfiguration.class)
@EnableConfigurationProperties({
    OpsAgentProperties.class,
    OpsFilterProperties.class,
    OpsEmergencyProperties.class
})
@ConditionalOnProperty(prefix = "cheeseim.ops.agent", name = "enabled", havingValue = "true", matchIfMissing = true)
public class OpsAgentAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(OpsLogLevelManager.class)
    public OpsLogLevelManager opsLogLevelManager(
            ObjectProvider<LoggingSystem> loggingSystemProvider,
            NodeIdentityProvider identityProvider) {
        LoggingSystem system = loggingSystemProvider.getIfAvailable(
                () -> LoggingSystem.get(OpsLogLevelManager.class.getClassLoader()));
        return new OpsLogLevelManager(system, identityProvider.getNodeId());
    }

    @Bean
    @ConditionalOnMissingBean(LifecycleController.class)
    public LifecycleController lifecycleController(
            NodeIdentityProvider identityProvider,
            ApplicationEventPublisher eventPublisher,
            ObjectProvider<QueueListenerControl> queueListenerControlProvider,
            ObjectProvider<DrainParticipant> drainParticipantsProvider) {
        return new LifecycleController(
                identityProvider,
                eventPublisher,
                queueListenerControlProvider,
                drainParticipantsProvider);
    }

    @Bean
    @ConditionalOnMissingBean(ConsulNodeRegistrar.class)
    public ConsulNodeRegistrar consulNodeRegistrar(
            OpsAgentProperties properties,
            NodeIdentityProvider identityProvider,
            Environment environment,
            ObjectProvider<ObjectMapper> objectMapperProvider,
            ObjectProvider<RestClient> restClientProvider) {
        return new ConsulNodeRegistrar(
                properties,
                identityProvider,
                environment,
                objectMapperProvider.getIfAvailable(ObjectMapper::new),
                restClientProvider.getIfAvailable(RestClient::create));
    }

    @Bean
    @ConditionalOnMissingBean(RuntimeTunableRegistry.class)
    public RuntimeTunableRegistry runtimeTunableRegistry(
            ApplicationContext applicationContext,
            NodeIdentityProvider identityProvider) {
        return new RuntimeTunableRegistry(applicationContext, identityProvider);
    }

    @Bean
    @ConditionalOnMissingBean({ContentFilterEngine.class, MessageContentFilter.class})
    public ContentFilterEngine contentFilterEngine(
            OpsFilterProperties filterProperties,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        return new ContentFilterEngine(
                filterProperties,
                redisTemplateProvider.getIfAvailable(),
                meterRegistryProvider.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean(ConsulRuntimeSyncPoller.class)
    public ConsulRuntimeSyncPoller consulRuntimeSyncPoller(
            OpsAgentProperties properties,
            NodeIdentityProvider identityProvider,
            RuntimeTunableRegistry configRegistry,
            ContentFilterEngine filterEngine,
            ObjectProvider<ObjectMapper> objectMapperProvider) {
        return new ConsulRuntimeSyncPoller(
                properties,
                identityProvider,
                configRegistry,
                filterEngine,
                objectMapperProvider.getIfAvailable(ObjectMapper::new));
    }

    @Bean
    @ConditionalOnMissingBean(OpsAgentService.class)
    public OpsAgentService opsAgentService(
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
        return new OpsAgentService(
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

    /**
     * 非 Web 服务（无嵌入式 Servlet 容器）自动启用 Netty 运维管理 HTTP 服务器。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnNotWebApplication
    @ConditionalOnProperty(
            prefix = "cheeseim.ops.agent.netty-management",
            name = "enabled",
            havingValue = "true",
            matchIfMissing = true)
    static class NettyManagementServerConfiguration {

        @Bean
        @ConditionalOnMissingBean(NettyOpsManagementServer.class)
        NettyOpsManagementServer nettyOpsManagementServer(
                Environment environment,
                OpsAgentService opsAgentService,
                ObjectProvider<ObjectMapper> objectMapperProvider,
                ObjectProvider<HealthEndpoint> healthEndpointProvider,
                ObjectProvider<HealthEndpointGroups> healthGroupsProvider,
                ObjectProvider<InfoEndpoint> infoEndpointProvider,
                ObjectProvider<OpsPrometheusScraper> prometheusScraperProvider) {
            ExecutorService executor = NettyOpsManagementServer.newDispatchExecutor();
            NettyOpsHttpHandler handler = new NettyOpsHttpHandler(
                    opsAgentService,
                    objectMapperProvider.getIfAvailable(ObjectMapper::new),
                    healthEndpointProvider,
                    healthGroupsProvider,
                    infoEndpointProvider,
                    prometheusScraperProvider,
                    executor);
            return new NettyOpsManagementServer(environment, handler, executor);
        }
    }
}
