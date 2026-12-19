package com.cheeseocean.im.infra.ops;

import com.cheeseocean.im.common.core.node.DrainParticipant;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.queue.QueueListenerControl;
import com.cheeseocean.im.common.core.send.MessageContentFilter;
import com.cheeseocean.im.infra.ops.config.ConsulRuntimeSyncPoller;
import com.cheeseocean.im.infra.ops.config.OpsEmergencyProperties;
import com.cheeseocean.im.infra.ops.config.RuntimeTunableRegistry;
import com.cheeseocean.im.infra.ops.filter.ContentFilterEngine;
import com.cheeseocean.im.infra.ops.filter.OpsFilterProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.info.GitProperties;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.client.RestClient;

/**
 * {@code ops-agent} 自动装配：注册全服务统一的 {@link NodeIdentityProvider}、
 * 临时日志调级管理器与 Consul 静态存活目录注册器。
 *
 * @author xxxcrel
 */
@AutoConfiguration
@EnableConfigurationProperties({
    OpsAgentProperties.class,
    OpsFilterProperties.class,
    OpsEmergencyProperties.class
})
@ConditionalOnProperty(prefix = "cheeseim.ops.agent", name = "enabled", havingValue = "true", matchIfMissing = true)
public class OpsAgentAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(NodeIdentityProvider.class)
    public NodeIdentityProvider nodeIdentityProvider(
            @Value("${cheeseim.node.id:}") String globalNodeId,
            @Value("${cheeseim.postoffice.node-id:}") String legacyPostOfficeNodeId,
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
                legacyPostOfficeNodeId,
                applicationName,
                clusterId,
                version,
                gitSha,
                activeProfiles,
                runtimeMode);
    }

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
}
