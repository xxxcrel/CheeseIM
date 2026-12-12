package com.cheeseocean.im.storage.postgres;

import com.cheeseocean.im.storage.jdbc.business.AbstractBusinessP2ContractTest;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/**
 * PostgreSQL 方言 P2 业务仓储契约测试（基于 H2 PostgreSQL 兼容模式执行真实 DDL 与 SQL）。
 *
 * @author xxxcrel
 */
class PostgresBusinessP2ContractTest extends AbstractBusinessP2ContractTest {

    private HikariDataSource dataSource;
    private JdbcTemplate jdbcTemplate;
    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void setUp() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:pg_biz_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH");
        config.setDriverClassName("org.h2.Driver");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(16);
        dataSource = new HikariDataSource(config);
        new ResourceDatabasePopulator(new ClassPathResource(PostgresSqlDialect.INSTANCE.businessSchemaLocation()))
                .execute(dataSource);
        jdbcTemplate = new JdbcTemplate(dataSource);
        transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Override
    protected JdbcTemplate jdbcTemplate() {
        return jdbcTemplate;
    }

    @Override
    protected TransactionTemplate transactionTemplate() {
        return transactionTemplate;
    }

    @Override
    protected SqlDialect dialect() {
        return PostgresSqlDialect.INSTANCE;
    }
}
