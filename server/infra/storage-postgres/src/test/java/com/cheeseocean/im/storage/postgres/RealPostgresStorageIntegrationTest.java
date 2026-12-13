package com.cheeseocean.im.storage.postgres;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.enums.MessageSource;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
import com.cheeseocean.im.storage.jdbc.business.JdbcConversationControlEventRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcConversationSequenceRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcConversationVersionLogRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcDeviceConversationDeliveryRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcGroupFanoutJobStore;
import com.cheeseocean.im.storage.jdbc.business.JdbcStorageRetentionCleaner;
import com.cheeseocean.im.storage.jdbc.business.JdbcStorageRetentionScheduler;
import com.cheeseocean.im.storage.jdbc.business.JdbcUserConversationSyncPointRepository;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcDataSourceFactory;
import com.cheeseocean.im.storage.jdbc.history.JdbcMessageHistoryRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 PostgreSQL 集成回归测试（仅当显式注入 {@code CHEESEIM_REAL_POSTGRES_URL} 时执行，CI 默认跳过）。
 *
 * <p>重点验证 {@code reWriteBatchedInserts=true}、真实 {@code ON CONFLICT} 原语、
 * {@code REQUIRES_NEW} 游标回滚隔离与 16 线程并发无死锁。</p>
 *
 * @author xxxcrel
 */
@EnabledIfEnvironmentVariable(named = "CHEESEIM_REAL_POSTGRES_URL", matches = ".+")
class RealPostgresStorageIntegrationTest {

    @Test
    void shouldPassRewriteBatchedInsertsConcurrencyAndRequiresNewIsolationOnRealPostgres() throws Exception {
        StoragePostgresProperties properties = new StoragePostgresProperties();
        properties.setUrl(System.getenv("CHEESEIM_REAL_POSTGRES_URL"));
        properties.setUsername(envOrDefault("CHEESEIM_REAL_POSTGRES_USERNAME", "postgres"));
        properties.setPassword(envOrDefault("CHEESEIM_REAL_POSTGRES_PASSWORD", ""));
        properties.setRewriteBatchedInserts(true);
        properties.setSchemaInitEnabled(true);
        properties.setMaximumPoolSize(16);

        try (HikariDataSource ds = StorageJdbcDataSourceFactory.createBusinessDataSource(
                PostgresSqlDialect.INSTANCE, properties, "real-pg-verify")) {
            StorageJdbcDataSourceFactory.initializeSchema(ds, PostgresSqlDialect.INSTANCE.historySchemaLocation());
            JdbcTemplate jdbc = StorageJdbcDataSourceFactory.createJdbcTemplate(ds, 10);
            DataSourceTransactionManager txManager = new DataSourceTransactionManager(ds);
            TransactionTemplate tx = StorageJdbcDataSourceFactory.createRequiredTransactionTemplate(txManager, 15);

            String tag = "it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

            // 1. History persistBatch under reWriteBatchedInserts=true: idempotent + seq conflict rollback
            JdbcMessageHistoryRepository historyRepo = new JdbcMessageHistoryRepository(
                    jdbc, tx, new ObjectMapper(), PostgresSqlDialect.INSTANCE);
            String convId = "g:" + tag;
            Message m1 = buildMessage("u1", "c1", "srv-" + tag + "-1", 1L);
            Message m2 = buildMessage("u2", "c2", "srv-" + tag + "-2", 2L);
            HistoryEvent ev = new HistoryEvent();
            ev.setConversationId(convId);
            ev.setMessages(List.of(m1, m2));
            historyRepo.persistBatch(List.of(ev));
            historyRepo.persistBatch(List.of(ev));
            assertThat(historyRepo.findRecentMessages(convId, 10)).hasSize(2);

            Message seqConflict = buildMessage("u3", "c3", "srv-" + tag + "-conflict", 1L);
            HistoryEvent conflictEv = new HistoryEvent();
            conflictEv.setConversationId(convId);
            conflictEv.setMessages(List.of(seqConflict));
            assertThatThrownBy(() -> historyRepo.persistBatch(List.of(conflictEv)))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(historyRepo.findMappingByClientMessageId(convId, "u3", "c3")).isNull();

            // 2. ControlEvent appendBatch under reWriteBatchedInserts=true + REQUIRES_NEW cursor isolation
            JdbcConversationControlEventRepository controlRepo =
                    new JdbcConversationControlEventRepository(jdbc, tx, PostgresSqlDialect.INSTANCE, 4);
            long expiresAt = System.currentTimeMillis() + 60_000L;
            ConversationControlEvent e1 = controlEvent("evt-" + tag + "-1", convId, "u1", expiresAt);
            ConversationControlEvent e2 = controlEvent("evt-" + tag + "-2", convId, "u1", expiresAt);
            List<ConversationControlEvent> firstBatch = controlRepo.appendBatch(List.of(e1, e2));
            assertThat(firstBatch).hasSize(2);
            assertThat(controlRepo.markDeliveredDirectly(e1.getEventId())).isTrue();

            ConversationControlEvent e3 = controlEvent("evt-" + tag + "-3", convId, "u1", expiresAt);
            List<ConversationControlEvent> replayBatch = controlRepo.appendBatch(List.of(e1, e3, e3));
            assertThat(replayBatch).hasSize(3);
            assertThat(replayBatch.get(0).getCursor()).isEqualTo(firstBatch.get(0).getCursor());
            assertThat(replayBatch.get(0).getDeliveryState()).isEqualTo(ControlEventDeliveryStateEnum.DELIVERED);
            assertThat(replayBatch.get(1).getCursor()).isEqualTo(replayBatch.get(2).getCursor());

            // 模拟外层业务事务回滚：新游标必须不与已提交事件撞号。
            long cursorBeforeRollback = replayBatch.get(1).getCursor();
            assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                for (int i = 0; i < 6; i++) {
                    controlRepo.append(controlEvent("evt-rb-" + tag + "-" + i, convId, "u1", expiresAt));
                }
                throw new RuntimeException("force rollback");
            })).hasMessage("force rollback");
            ConversationControlEvent afterRollback = controlRepo.append(
                    controlEvent("evt-after-rb-" + tag, convId, "u1", expiresAt));
            assertThat(afterRollback.getCursor()).isGreaterThan(cursorBeforeRollback);

            // 3. 16-thread concurrent stress across sequence, syncPoint, deviceDelivery, fanout, versionLog
            JdbcConversationSequenceRepository seqRepo =
                    new JdbcConversationSequenceRepository(jdbc, tx, PostgresSqlDialect.INSTANCE);
            JdbcUserConversationSyncPointRepository syncRepo =
                    new JdbcUserConversationSyncPointRepository(jdbc, tx, PostgresSqlDialect.INSTANCE);
            JdbcDeviceConversationDeliveryRepository deliveryRepo =
                    new JdbcDeviceConversationDeliveryRepository(jdbc, tx, PostgresSqlDialect.INSTANCE);
            JdbcGroupFanoutJobStore fanoutStore =
                    new JdbcGroupFanoutJobStore(jdbc, tx, PostgresSqlDialect.INSTANCE, 604_800L);
            JdbcConversationVersionLogRepository versionRepo =
                    new JdbcConversationVersionLogRepository(jdbc, tx, PostgresSqlDialect.INSTANCE);

            ExecutorService pool = Executors.newFixedThreadPool(16);
            try {
                List<Callable<Long>> seqTasks = new ArrayList<>();
                for (int i = 0; i < 32; i++) {
                    seqTasks.add(() -> seqRepo.allocate(convId, 10L));
                }
                Set<Long> starts = new HashSet<>();
                for (Future<Long> f : pool.invokeAll(seqTasks)) {
                    starts.add(f.get());
                }
                assertThat(starts).hasSize(32);
                assertThat(seqRepo.getMaxSeq(convId)).isEqualTo(320L);

                List<Callable<Void>> hotTasks = new ArrayList<>();
                for (int i = 1; i <= 32; i++) {
                    long seq = i * 5L;
                    int idx = i;
                    hotTasks.add(() -> {
                        syncRepo.updateReadSeqBatch(List.of(
                                new UserConversationSyncPointRepository.ReadSeqUpdate("u-" + tag, convId, seq)));
                        deliveryRepo.updateDeliveredSeqBatch(List.of(
                                new DeviceConversationDeliveryRepository.DeliveredSeqUpdate(
                                        "u-" + tag, "dev-1", convId, seq)));
                        fanoutStore.claim("job-" + tag + ":" + idx, 1L, "owner-" + idx, 1_000L, 30_000L);
                        return null;
                    });
                }
                for (Future<Void> f : pool.invokeAll(hotTasks)) {
                    f.get();
                }
                assertThat(syncRepo.getReadSeq("u-" + tag, convId)).isEqualTo(160L);

                List<Callable<ConversationVersionLog>> idemTasks = new ArrayList<>();
                for (int i = 0; i < 16; i++) {
                    idemTasks.add(() -> versionRepo.appendIdempotent(
                            "u-" + tag, convId, ConversationVersionOperation.UPDATE, "idem-" + tag));
                }
                Set<Long> versions = new HashSet<>();
                for (Future<ConversationVersionLog> f : pool.invokeAll(idemTasks)) {
                    versions.add(f.get().getVersion());
                }
                assertThat(versions).containsExactly(1L);
            } finally {
                pool.shutdownNow();
            }

            // 4. Retention scheduler cleanup on real Postgres
            jdbc.update("UPDATE im_control_event SET expires_at = ? WHERE conversation_id = ?",
                    System.currentTimeMillis() - 1_000L, convId);
            JdbcStorageRetentionCleaner cleaner = new JdbcStorageRetentionCleaner(fanoutStore, versionRepo, controlRepo);
            JdbcStorageRetentionScheduler scheduler = new JdbcStorageRetentionScheduler(
                    cleaner, null, false, 60_000L, 2, 5_000L, 86_400_000L);
            JdbcStorageRetentionCleaner.CleanupSummary summary = scheduler.runCycleSafely();
            assertThat(summary.deletedControlEvents()).isGreaterThanOrEqualTo(4);
        }
    }

    private static Message buildMessage(String senderId, String clientMsgId, String serverMsgId, long seq) {
        Message message = new Message();
        message.setSenderId(senderId);
        message.setSenderNickName(senderId);
        message.setClientMsgId(clientMsgId);
        message.setServerMsgId(serverMsgId);
        message.setSeq(seq);
        message.setChatType(ChatType.GROUP);
        message.setContentType(ContentType.TEXT);
        message.setContent("hello".getBytes(StandardCharsets.UTF_8));
        message.setSendTime(1_000L + seq);
        message.setCreateTime(1_000L + seq);
        message.setStatus(MessageStatus.ACCEPTED);
        message.setPlatformType(PlatformType.OSX);
        message.setSource(MessageSource.USER);
        MessageOptions options = new MessageOptions();
        options.setNeedUnreadCount(true);
        message.setOptions(options);
        return message;
    }

    private static ConversationControlEvent controlEvent(
            String eventId,
            String convId,
            String targetUserId,
            long expiresAt) {
        ConversationControlEvent event = new ConversationControlEvent();
        event.setEventId(eventId);
        event.setConversationId(convId);
        event.setType(ControlEventTypeEnum.READ_ADVANCED);
        event.setTargetUserIds(List.of(targetUserId));
        event.setPayload("{}");
        event.setExpiresAt(expiresAt);
        return event;
    }

    private static String envOrDefault(String key, String fallback) {
        String value = System.getenv(key);
        return value == null ? fallback : value;
    }
}
