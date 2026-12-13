package com.cheeseocean.im.storage.mysql;

import com.zaxxer.hikari.HikariConfig;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 MySQL 8.0+ 方言原语不使用宽泛 {@code INSERT IGNORE} 且关闭服务端预编译、强制 UTC 时区与锁超时。
 *
 * @author xxxcrel
 */
class MysqlSqlDialectTest {

    @Test
    void dialectPrimitivesShouldUseOnDuplicateKeyAndSafeDriverOptions() {
        String insertIgnore = MysqlSqlDialect.INSTANCE.insertIgnore(
                "im_message_history",
                List.of("conversation_id", "seq"),
                List.of("conversation_id", "seq"));
        assertThat(insertIgnore)
                .doesNotContain("INSERT IGNORE")
                .isEqualTo("INSERT INTO im_message_history (conversation_id, seq) VALUES (?, ?) "
                        + "ON DUPLICATE KEY UPDATE conversation_id = conversation_id");

        String monotonic = MysqlSqlDialect.INSTANCE.upsertMonotonicMax(
                "im_device_conversation_delivery",
                List.of("user_id", "device_id", "conversation_id", "delivered_seq"),
                List.of("user_id", "device_id", "conversation_id"),
                "delivered_seq");
        assertThat(monotonic)
                .contains("ON DUPLICATE KEY UPDATE delivered_seq = GREATEST(delivered_seq, VALUES(delivered_seq))");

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
