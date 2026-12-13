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
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 PostgreSQL 方言 SQL 原语、连接池超时参数及过期清理调度器行为。
 *
 * @author xxxcrel
 */
class PostgresSqlDialectTest {

    @Test
    void dialectPrimitivesShouldEmitNativePostgresUpsertAndDriverTimeouts() {
        String upsert = PostgresSqlDialect.INSTANCE.upsert(
                "im_user",
                List.of("user_id", "nickname"),
                List.of("user_id"),
                List.of("nickname"));
        assertThat(upsert)
                .isEqualTo("INSERT INTO im_user (user_id, nickname) VALUES (?, ?) "
                        + "ON CONFLICT (user_id) DO UPDATE SET nickname = EXCLUDED.nickname");

        String monotonic = PostgresSqlDialect.INSTANCE.upsertMonotonicMax(
                "im_user_conversation_sync_point",
                List.of("user_id", "conversation_id", "read_seq", "max_seq", "min_seq"),
                List.of("user_id", "conversation_id"),
                "read_seq");
        assertThat(monotonic)
                .contains("ON CONFLICT (user_id, conversation_id) DO UPDATE SET "
                        + "read_seq = GREATEST(im_user_conversation_sync_point.read_seq, EXCLUDED.read_seq)");

        String add = PostgresSqlDialect.INSTANCE.upsertAdd(
                "im_conversation_sequence",
                List.of("conversation_id", "max_seq", "min_seq"),
                List.of("conversation_id"),
                "max_seq");
        assertThat(add)
                .contains("ON CONFLICT (conversation_id) DO UPDATE SET "
                        + "max_seq = im_conversation_sequence.max_seq + EXCLUDED.max_seq");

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
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            JdbcConversationControlEventRepository eventRepo =
                    new JdbcConversationControlEventRepository(jdbc, tx, H2PostgresTestDialect.INSTANCE);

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
            jdbc.update("UPDATE im_control_event SET expires_at = ?", System.currentTimeMillis() - 1_000L);

            JdbcStorageRetentionCleaner cleaner = new JdbcStorageRetentionCleaner(null, null, eventRepo);
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            JdbcStorageRetentionScheduler scheduler = new JdbcStorageRetentionScheduler(
                    cleaner, registry, false, 60_000L, 2, 5_000L, 86_400_000L);

            JdbcStorageRetentionCleaner.CleanupSummary summary = scheduler.runCycleSafely();
            assertThat(summary.deletedControlEvents()).isEqualTo(5);
            assertThat(registry.counter("cheeseim_storage_retention_deleted_total", "table", "im_control_event")
                    .count()).isEqualTo(5.0d);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM im_control_event", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM im_control_event_target", Integer.class)).isZero();
        }
    }
}
