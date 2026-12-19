package com.cheeseocean.im.common.core.startup;

import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderRegistry;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.QueueListenerControl;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * 进程启动摘要自动装配，统一覆盖单模块部署与 {@code all-in-one} 聚合启动场景。
 *
 * @author xxxcrel
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "cheeseim.startup.summary", name = "enabled", havingValue = "true", matchIfMissing = true)
public class StartupSummaryAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public StartupSummaryRunner startupSummaryRunner(
            Environment environment,
            ObjectProvider<NodeIdentityProvider> nodeIdentityProvider,
            ObjectProvider<QueueAdapter> queueAdapter,
            ObjectProvider<QueueListenerControl> queueListenerControl,
            ObjectProvider<ObjectStorageProviderRegistry> objectStorageRegistry,
            ObjectProvider<StartupSummaryContributor> contributors) {
        return new StartupSummaryRunner(
                environment,
                nodeIdentityProvider,
                queueAdapter,
                queueListenerControl,
                objectStorageRegistry,
                contributors);
    }
}
