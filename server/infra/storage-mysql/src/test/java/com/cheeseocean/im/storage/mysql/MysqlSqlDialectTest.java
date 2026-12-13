package com.cheeseocean.im.storage.mysql;

import com.zaxxer.hikari.HikariConfig;
import org.jooq.SQLDialect;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 MySQL 8.0+ 方言配置、关闭服务端预编译、强制 UTC 时区与锁超时参数。
 *
 * @author xxxcrel
 */
class MysqlSqlDialectTest {

    @Test
    void dialectShouldBindMysqlJooqDialectAndSafeDriverOptions() {
        assertThat(MysqlSqlDialect.INSTANCE.jooqDialect()).isEqualTo(SQLDialect.MYSQL);
        assertThat(MysqlSqlDialect.INSTANCE.defaultDriverClassName()).isEqualTo("com.mysql.cj.jdbc.Driver");

        StorageMysqlProperties properties = new StorageMysqlProperties();
        properties.setLockTimeoutMs(4_000L);
        properties.setSocketTimeoutSeconds(25);
        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl("jdbc:mysql://127.0.0.1:3306/cheese_im");
        MysqlSqlDialect.INSTANCE.configureDataSource(hikari, properties);

        assertThat(hikari.getDataSourceProperties().getProperty("useServerPrepStmts")).isEqualTo("false");
        assertThat(hikari.getDataSourceProperties().getProperty("connectionTimeZone")).isEqualTo("UTC");
        assertThat(hikari.getDataSourceProperties().getProperty("forceConnectionTimeZoneToSession")).isEqualTo("true");
        assertThat(hikari.getDataSourceProperties().getProperty("socketTimeout")).isEqualTo("25000");
        assertThat(hikari.getDataSourceProperties().getProperty("sessionVariables"))
                .isEqualTo("innodb_lock_wait_timeout=4");
    }
}
