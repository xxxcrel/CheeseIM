package com.cheeseocean.im.storage.postgres;

import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.storage.ConditionalOnStorageEngine;
import com.cheeseocean.im.common.core.storage.StorageDomain;
import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.common.core.storage.StorageHealthProbe;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator;
import com.cheeseocean.im.storage.jdbc.business.JdbcConversationSequenceRepository;
import com.cheeseocean.im.storage.jdbc.config.BusinessJdbcContext;
import com.cheeseocean.im.storage.jdbc.config.JdbcStorageHealthProbe;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcDataSourceFactory;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcRuntime;
import com.cheeseocean.im.storage.jdbc.history.JdbcMessageHistoryRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * PostgreSQL 历史存储自动装配。
 *
 * <p>仅当当前进程启用 {@link StorageDomain#HISTORY} 且全局存储引擎为 {@link StorageEngineType#POSTGRES} 时激活；
 * 未显式配置独立 {@code history.url} 时复用业务连接池与事务管理器，并合并就绪探针避免重复探活。</p>
 *
 * @author xxxcrel
 */
@AutoConfiguration(after = BusinessPostgresAutoConfiguration.class)
@ConditionalOnStorageEngine(domain = StorageDomain.HISTORY, engine = StorageEngineType.POSTGRES)
@EnableConfigurationProperties(StoragePostgresProperties.class)
public class HistoryPostgresAutoConfiguration {

    static final String RUNTIME_BEAN = "historyPostgresRuntime";

    @Bean(name = RUNTIME_BEAN)
    @ConditionalOnMissingBean(name = RUNTIME_BEAN)
    public StorageJdbcRuntime historyPostgresRuntime(
            StoragePostgresProperties properties,
            ObjectProvider<BusinessJdbcContext> sharedBusinessContext) {
        BusinessJdbcContext shared = sharedBusinessContext.getIfAvailable();
        if (shared != null && !properties.hasDedicatedHistoryUrl()) {
            if (properties.isSchemaInitEnabled()) {
                StorageJdbcDataSourceFactory.initializeSchema(
                        shared.dataSource(),
                        PostgresSqlDialect.INSTANCE.historySchemaLocation());
            }
            return StorageJdbcRuntime.borrowed(shared);
        }
        HikariDataSource dedicated = StorageJdbcDataSourceFactory.createHistoryDataSource(
                PostgresSqlDialect.INSTANCE,
                properties,
                "cheeseim-history-postgres");
        return StorageJdbcRuntime.owned(
                dedicated,
                PostgresSqlDialect.INSTANCE,
                properties.getQueryTimeoutSeconds(),
                properties.getTransactionTimeoutSeconds());
    }

    @Bean
    @ConditionalOnMissingBean(ConversationSeqAllocator.class)
    public ConversationSeqAllocator conversationSeqAllocator() {
        return new ConversationSeqAllocator();
    }

    @Bean
    @ConditionalOnMissingBean(MessageHistoryRepository.class)
    public JdbcMessageHistoryRepository postgresMessageHistoryRepository(
            @Qualifier(RUNTIME_BEAN) StorageJdbcRuntime runtime,
            ObjectMapper objectMapper,
            ObjectProvider<ConversationSeqAllocator> seqAllocatorProvider,
            Environment environment) {
        ConversationSeqAllocator seqAllocator = seqAllocatorProvider.getIfAvailable(ConversationSeqAllocator::new);
        Long historyDays = environment.getProperty("cheeseim.storage.retention.history-days", Long.class);
        long historyRetentionMillis = historyDays == null || historyDays <= 0L ? 0L : historyDays * 86_400_000L;
        return new JdbcMessageHistoryRepository(
                runtime.dsl(),
                runtime.transactionTemplate(),
                objectMapper,
                seqAllocator,
                historyRetentionMillis);
    }

    @Bean
    @ConditionalOnMissingBean(ConversationSequenceRepository.class)
    public ConversationSequenceRepository postgresConversationSequenceRepository(
            @Qualifier(RUNTIME_BEAN) StorageJdbcRuntime runtime) {
        return new JdbcConversationSequenceRepository(runtime.dsl(), runtime.transactionTemplate());
    }

    @Bean(name = "postgresHistoryStorageHealthProbe")
    @ConditionalOnMissingBean(name = "postgresHistoryStorageHealthProbe")
    public StorageHealthProbe postgresHistoryStorageHealthProbe(
            @Qualifier(RUNTIME_BEAN) StorageJdbcRuntime runtime,
            StoragePostgresProperties properties) {
        if (!runtime.isOwned()) {
            // 同池复用时由业务域探针统一探活，避免每次 readiness 对同一数据库重复执行 SELECT 1。
            return () -> null;
        }
        return new JdbcStorageHealthProbe(
                "history:postgres",
                StorageEngineType.POSTGRES,
                runtime.dataSource(),
                JdbcStorageHealthProbe.clampTimeout(properties.getHealthCheckTimeoutSeconds()));
    }
}
