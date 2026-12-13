package com.cheeseocean.im.storage.mysql;

import com.cheeseocean.im.storage.jdbc.business.AbstractBusinessP3ContractTest;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcDataSourceFactory;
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
 * MySQL 方言下 P3 业务存储 9 个热路径与事务仓储契约测试。
 *
 * @author xxxcrel
 */
class MysqlBusinessP3ContractTest extends AbstractBusinessP3ContractTest {

    private HikariDataSource dataSource;
    private DSLContext dsl;
    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void setUp() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:mysql_biz_p3_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH");
        config.setDriverClassName("org.h2.Driver");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(16);
        dataSource = new HikariDataSource(config);
        new ResourceDatabasePopulator(new ClassPathResource(MysqlSqlDialect.INSTANCE.businessSchemaLocation()))
                .execute(dataSource);
        dsl = StorageJdbcDataSourceFactory.createDslContext(dataSource, MysqlSqlDialect.INSTANCE, 10);
        transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Override
    protected DSLContext dsl() {
        return dsl;
    }

    @Override
    protected TransactionTemplate transactionTemplate() {
        return transactionTemplate;
    }
}
