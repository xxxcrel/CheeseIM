package com.cheeseocean.im.storage.mysql;

import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcDataSourceFactory;
import com.cheeseocean.im.storage.jdbc.history.AbstractMessageHistoryRepositoryContractTest;
import com.cheeseocean.im.storage.jdbc.history.JdbcMessageHistoryRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/**
 * MySQL 方言历史存储契约测试（基于 H2 MySQL 兼容模式执行真实 DDL 与 jOOQ DSL）。
 *
 * @author xxxcrel
 */
class MysqlMessageHistoryContractTest extends AbstractMessageHistoryRepositoryContractTest {

    private HikariDataSource dataSource;
    private MessageHistoryRepository repository;

    @BeforeEach
    void setUp() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:mysql_history_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH");
        config.setDriverClassName("org.h2.Driver");
        config.setUsername("sa");
        config.setPassword("");
        dataSource = new HikariDataSource(config);
        new ResourceDatabasePopulator(new ClassPathResource(MysqlSqlDialect.INSTANCE.historySchemaLocation()))
                .execute(dataSource);
        DSLContext dsl = StorageJdbcDataSourceFactory.createDslContext(dataSource, MysqlSqlDialect.INSTANCE, 10);
        TransactionTemplate transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        repository = new JdbcMessageHistoryRepository(dsl, transactionTemplate, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Override
    protected MessageHistoryRepository repository() {
        return repository;
    }
}
