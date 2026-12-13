package com.cheeseocean.im.storage.postgres;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.storage.jdbc.business.JdbcConversationControlEventRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcStorageRetentionCleaner;
import com.cheeseocean.im.storage.jdbc.business.JdbcStorageRetentionScheduler;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcDataSourceFactory;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static com.cheeseocean.im.storage.jdbc.jooq.tables.ImControlEvent.IM_CONTROL_EVENT;
import static com.cheeseocean.im.storage.jdbc.jooq.tables.ImControlEventTarget.IM_CONTROL_EVENT_TARGET;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 PostgreSQL 方言配置、连接池超时参数及过期清理调度器行为。
 *
 * @author xxxcrel
 */
class PostgresSqlDialectTest {

    @Test
    void dialectShouldBindPostgresJooqDialectAndDriverTimeouts() {
        assertThat(PostgresSqlDialect.INSTANCE.jooqDialect()).isEqualTo(SQLDialect.POSTGRES);
        assertThat(PostgresSqlDialect.INSTANCE.defaultDriverClassName()).isEqualTo("org.postgresql.Driver");

        StoragePostgresProperties properties = new StoragePostgresProperties();
        properties.setRewriteBatchedInserts(true);
        properties.setLockTimeoutMs(3_000L);
        properties.setSocketTimeoutSeconds(20);
        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl("jdbc:postgresql://127.0.0.1:5432/cheese_im");
        PostgresSqlDialect.INSTANCE.configureDataSource(hikari, properties);

        assertThat(hikari.getDataSourceProperties().getProperty("reWriteBatchedInserts")).isEqualTo("true");
        assertThat(hikari.getDataSourceProperties().getProperty("socketTimeout")).isEqualTo("20");
        assertThat(hikari.getDataSourceProperties().getProperty("options")).isEqualTo("-c lock_timeout=3000");
    }

    @Test
    void retentionSchedulerShouldDrainMultipleBatchesAndRecordMetrics() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:pg_ret_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH");
        config.setDriverClassName("org.h2.Driver");
        config.setUsername("sa");
        config.setPassword("");
        try (HikariDataSource ds = new HikariDataSource(config)) {
            StorageJdbcDataSourceFactory.initializeSchema(ds, PostgresSqlDialect.INSTANCE.businessSchemaLocation());
            DSLContext dsl = StorageJdbcDataSourceFactory.createDslContext(ds, PostgresSqlDialect.INSTANCE, 10);
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            JdbcConversationControlEventRepository eventRepo =
                    new JdbcConversationControlEventRepository(dsl, tx);

            long expiresAt = System.currentTimeMillis() + 60_000L;
            for (int i = 0; i < 5; i++) {
                ConversationControlEvent event = new ConversationControlEvent();
                event.setEventId("evt-ret-" + i);
                event.setConversationId("s:u1:u2");
                event.setType(ControlEventTypeEnum.READ_ADVANCED);
                event.setTargetUserIds(List.of("u1"));
                event.setPayload("{}");
                event.setExpiresAt(expiresAt);
                eventRepo.append(event);
            }
            // 将过期时间推进至过去，验证分批上限为 2 时单轮循环清空全部 5 条。
            dsl.update(IM_CONTROL_EVENT)
                    .set(IM_CONTROL_EVENT.EXPIRES_AT, System.currentTimeMillis() - 1_000L)
                    .execute();

            JdbcStorageRetentionCleaner cleaner = new JdbcStorageRetentionCleaner(null, null, eventRepo);
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            JdbcStorageRetentionScheduler scheduler = new JdbcStorageRetentionScheduler(
                    cleaner, registry, false, 60_000L, 2, 5_000L, 86_400_000L);

            JdbcStorageRetentionCleaner.CleanupSummary summary = scheduler.runCycleSafely();
            assertThat(summary.deletedControlEvents()).isEqualTo(5);
            assertThat(registry.counter("cheeseim_storage_retention_deleted_total", "table", "im_control_event")
                    .count()).isEqualTo(5.0d);
            assertThat(dsl.fetchCount(IM_CONTROL_EVENT)).isZero();
            assertThat(dsl.fetchCount(IM_CONTROL_EVENT_TARGET)).isZero();
        }
    }
}
