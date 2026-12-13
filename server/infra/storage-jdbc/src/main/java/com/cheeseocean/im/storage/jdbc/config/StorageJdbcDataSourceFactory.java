package com.cheeseocean.im.storage.jdbc.config;

import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.conf.RenderNameCase;
import org.jooq.conf.RenderQuotedNames;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;
import org.jooq.impl.DataSourceConnectionProvider;
import org.jooq.impl.DefaultConfiguration;
import org.jooq.impl.DefaultExecuteListenerProvider;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.regex.Pattern;

/**
 * 关系型历史/业务存储 HikariDataSource、JdbcTemplate 与 TransactionTemplate 统一工厂。
 *
 * @author xxxcrel
 */
public final class StorageJdbcDataSourceFactory {

    static {
        System.setProperty("org.jooq.no-logo", "true");
        System.setProperty("org.jooq.no-tips", "true");
    }

    private StorageJdbcDataSourceFactory() {
    }

    public static HikariDataSource createBusinessDataSource(
            SqlDialect dialect,
            StorageJdbcProperties properties,
            String poolName) {
        String jdbcUrl = properties.effectiveBusinessUrl();
        if (jdbcUrl == null) {
            throw new IllegalStateException(
                    "cheeseim.storage." + dialect.engineType().getCode()
                            + ".url must be configured when business storage is "
                            + dialect.engineType().getCode());
        }
        HikariDataSource dataSource = buildDataSource(
                dialect,
                properties,
                jdbcUrl,
                properties.getUsername(),
                properties.getPassword(),
                properties.getMaximumPoolSize(),
                properties.getMinimumIdle(),
                poolName);
        if (properties.isSchemaInitEnabled()) {
            initializeSchemaOrClose(dataSource, dialect.businessSchemaLocation());
        }
        return dataSource;
    }

    public static HikariDataSource createHistoryDataSource(
            SqlDialect dialect,
            StorageJdbcProperties properties,
            String poolName) {
        String jdbcUrl = properties.effectiveHistoryUrl();
        if (jdbcUrl == null) {
            throw new IllegalStateException(
                    "cheeseim.storage." + dialect.engineType().getCode()
                            + ".url (or history.url) must be configured when history storage is "
                            + dialect.engineType().getCode());
        }
        HikariDataSource dataSource = buildDataSource(
                dialect,
                properties,
                jdbcUrl,
                properties.effectiveHistoryUsername(),
                properties.effectiveHistoryPassword(),
                properties.effectiveHistoryMaximumPoolSize(),
                properties.effectiveHistoryMinimumIdle(),
                poolName);
        if (properties.isSchemaInitEnabled()) {
            initializeSchemaOrClose(dataSource, dialect.historySchemaLocation());
        }
        return dataSource;
    }

    /**
     * 在给定数据源上执行幂等建表脚本；若建表失败则立即关闭独占连接池防止泄漏。
     */
    private static void initializeSchemaOrClose(HikariDataSource dataSource, String schemaLocation) {
        try {
            initializeSchema(dataSource, schemaLocation);
        } catch (RuntimeException ex) {
            try {
                dataSource.close();
            } catch (RuntimeException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
    }

    private static final Pattern PG_STORAGE_PARAM_ALTER = Pattern.compile(
            "(?is)ALTER\\s+TABLE\\s+[\\w.]+\\s+SET\\s*\\([^;]+\\)\\s*;");
    private static final Pattern MYSQL_TABLE_ENGINE_CLAUSE = Pattern.compile(
            "(?i)\\)\\s*ENGINE\\s*=\\s*InnoDB[^;]*;");

    /**
     * 在给定数据源上执行幂等建表脚本；真实 PostgreSQL/MySQL 原样执行权威 {@code distro/} DDL，
     * 仅 H2 内存单测场景剥离 H2 不支持的引擎/HOT 存储参数子句。
     */
    public static void initializeSchema(DataSource dataSource, String schemaLocation) {
        ClassPathResource source = new ClassPathResource(schemaLocation);
        if (!isH2DataSource(dataSource)) {
            new ResourceDatabasePopulator(source).execute(dataSource);
            return;
        }
        try {
            String rawSql = new String(source.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String adapted = PG_STORAGE_PARAM_ALTER.matcher(rawSql).replaceAll("");
            adapted = MYSQL_TABLE_ENGINE_CLAUSE.matcher(adapted).replaceAll(");");
            new ResourceDatabasePopulator(new ByteArrayResource(adapted.getBytes(StandardCharsets.UTF_8)))
                    .execute(dataSource);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read schema resource: " + schemaLocation, ex);
        }
    }

    private static boolean isH2DataSource(DataSource dataSource) {
        if (dataSource instanceof HikariDataSource hikari) {
            String url = hikari.getJdbcUrl();
            if (url != null) {
                return url.startsWith("jdbc:h2:");
            }
        }
        try (Connection conn = dataSource.getConnection()) {
            String product = conn.getMetaData().getDatabaseProductName();
            return product != null && product.equalsIgnoreCase("H2");
        } catch (SQLException ex) {
            return false;
        }
    }

    public static JdbcTemplate createJdbcTemplate(DataSource dataSource, int queryTimeoutSeconds) {
        JdbcTemplate template = new JdbcTemplate(dataSource);
        if (queryTimeoutSeconds > 0) {
            template.setQueryTimeout(queryTimeoutSeconds);
        }
        return template;
    }

    /**
     * 构造绑定 Spring 事务上下文与异常翻译器的 jOOQ {@link DSLContext}。
     *
     * <p>真实 PostgreSQL/MySQL 使用对应原生方言；H2 内存单测自动切换为 {@link SQLDialect#H2}
     * 以支持标准 {@code MERGE INTO} 原子 upsert，不污染生产 SQL 渲染。</p>
     */
    public static DSLContext createDslContext(
            DataSource dataSource,
            SqlDialect dialect,
            int queryTimeoutSeconds) {
        SQLDialect effectiveDialect = isH2DataSource(dataSource) ? SQLDialect.H2 : dialect.jooqDialect();
        return createDslContext(dataSource, effectiveDialect, queryTimeoutSeconds);
    }

    public static DSLContext createDslContext(
            DataSource dataSource,
            SQLDialect sqlDialect,
            int queryTimeoutSeconds) {
        DataSource txAware = dataSource instanceof TransactionAwareDataSourceProxy
                ? dataSource
                : new TransactionAwareDataSourceProxy(dataSource);
        Settings settings = createJooqSettings(queryTimeoutSeconds);
        DefaultConfiguration configuration = new DefaultConfiguration();
        configuration.set(new DataSourceConnectionProvider(txAware));
        configuration.set(sqlDialect);
        configuration.set(settings);
        configuration.set(new DefaultExecuteListenerProvider(new SpringJooqExceptionTranslator(dataSource)));
        return DSL.using(configuration);
    }

    public static Settings createJooqSettings(int queryTimeoutSeconds) {
        Settings settings = new Settings()
                .withRenderSchema(false)
                .withRenderQuotedNames(RenderQuotedNames.NEVER)
                .withRenderNameCase(RenderNameCase.LOWER)
                .withExecuteLogging(false);
        if (queryTimeoutSeconds > 0) {
            settings.setQueryTimeout(queryTimeoutSeconds);
        }
        return settings;
    }

    public static TransactionTemplate createTransactionTemplate(
            PlatformTransactionManager transactionManager,
            int timeoutSeconds,
            int propagationBehavior) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(propagationBehavior);
        if (timeoutSeconds > 0) {
            template.setTimeout(timeoutSeconds);
        }
        return template;
    }

    public static TransactionTemplate createRequiredTransactionTemplate(
            PlatformTransactionManager transactionManager,
            int timeoutSeconds) {
        return createTransactionTemplate(
                transactionManager, timeoutSeconds, TransactionDefinition.PROPAGATION_REQUIRED);
    }

    public static TransactionTemplate createRequiresNewTransactionTemplate(
            PlatformTransactionManager transactionManager,
            int timeoutSeconds) {
        return createTransactionTemplate(
                transactionManager, timeoutSeconds, TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private static HikariDataSource buildDataSource(
            SqlDialect dialect,
            StorageJdbcProperties properties,
            String jdbcUrl,
            String username,
            String password,
            int configuredMaxPool,
            int configuredMinIdle,
            String poolName) {
        HikariConfig config = new HikariConfig();
        config.setPoolName(poolName);
        config.setJdbcUrl(jdbcUrl);
        String driver = properties.getDriverClassName();
        config.setDriverClassName(
                (driver == null || driver.isBlank()) ? dialect.defaultDriverClassName() : driver);
        if (username != null) {
            config.setUsername(username);
        }
        if (password != null) {
            config.setPassword(password);
        }
        int maxPool = Math.max(1, configuredMaxPool);
        config.setMaximumPoolSize(maxPool);
        config.setMinimumIdle(Math.max(0, Math.min(configuredMinIdle, maxPool)));
        config.setConnectionTimeout(Math.max(1_000L, properties.getConnectionTimeoutMs()));
        config.setIdleTimeout(Math.max(10_000L, properties.getIdleTimeoutMs()));
        config.setMaxLifetime(Math.max(30_000L, properties.getMaxLifetimeMs()));
        dialect.configureDataSource(config, properties);
        return new HikariDataSource(config);
    }
}
