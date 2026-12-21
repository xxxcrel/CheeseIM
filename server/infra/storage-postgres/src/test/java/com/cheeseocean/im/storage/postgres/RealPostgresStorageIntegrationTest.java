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
import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.send.MessageSendFingerprint;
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
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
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

import static com.cheeseocean.im.storage.jdbc.jooq.tables.ImControlEvent.IM_CONTROL_EVENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 PostgreSQL 集成回归测试（仅当显式注入 {@code CHEESEIM_REAL_POSTGRES_URL} 时执行，CI 默认跳过）。
 *
 * <p>重点验证 jOOQ DSL 在真实 PG 下 {@code reWriteBatchedInserts=true}、{@code BYTEA} 空值绑定、
 * {@code ON CONFLICT} 原语、{@code REQUIRES_NEW} 游标回滚隔离与 16 线程并发无死锁。</p>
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
            DSLContext dsl = StorageJdbcDataSourceFactory.createDslContext(ds, PostgresSqlDialect.INSTANCE, 10);
            DataSourceTransactionManager txManager = new DataSourceTransactionManager(ds);
            TransactionTemplate tx = StorageJdbcDataSourceFactory.createRequiredTransactionTemplate(txManager, 15);

            String tag = "it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

            // 1. History commitBatch under reWriteBatchedInserts=true: idempotent + null BYTEA + fingerprint conflict rollback
            JdbcMessageHistoryRepository historyRepo = new JdbcMessageHistoryRepository(
                    dsl, tx, new ObjectMapper());
            String convId = "g:" + tag;
            Message m1 = buildMessage("u1", "c1", "srv-" + tag + "-1", "hello".getBytes(StandardCharsets.UTF_8));
            Message m2 = buildMessage("u2", "c2", "srv-" + tag + "-2", null);
            List<HistoryCommitInput> firstInputs = List.of(
                    new HistoryCommitInput(0, convId, MessageSendFingerprint.payload(m1), m1, 1L, false),
                    new HistoryCommitInput(1, convId, MessageSendFingerprint.payload(m2), m2, 1L, false));
            List<HistoryCommitResult> committed = historyRepo.commitBatch(firstInputs);
            assertThat(committed).hasSize(2);
            assertThat(committed.get(0).status()).isEqualTo(HistoryCommitStatus.NEWLY_COMMITTED);
            assertThat(committed.get(1).status()).isEqualTo(HistoryCommitStatus.NEWLY_COMMITTED);
            List<HistoryCommitResult> replayed = historyRepo.commitBatch(firstInputs);
            assertThat(replayed).extracting(HistoryCommitResult::status)
                    .containsExactly(HistoryCommitStatus.REPLAYED_EXISTING, HistoryCommitStatus.REPLAYED_EXISTING);
            assertThat(historyRepo.findRecentMessages(convId, 10)).hasSize(2);
            assertThat(historyRepo.findSlot(convId, 2L).getContent()).isNull();

            Message conflictMsg = buildMessage("u1", "c1", "srv-" + tag + "-1",
                    "tampered".getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> historyRepo.commitBatch(List.of(
                    new HistoryCommitInput(4, convId, MessageSendFingerprint.payload(conflictMsg), conflictMsg, 1L, false))))
                    .isInstanceOf(HistoryIdentityConflictException.class)
                    .satisfies(ex -> assertThat(((HistoryIdentityConflictException) ex).getOriginalIndex())
                            .isEqualTo(4));
            assertThat(historyRepo.findCommittedMaxSeq(convId)).isEqualTo(2L);

            // 2. ControlEvent appendBatch under reWriteBatchedInserts=true + REQUIRES_NEW cursor isolation
            JdbcConversationControlEventRepository controlRepo =
                    new JdbcConversationControlEventRepository(dsl, tx, 4);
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
                    new JdbcConversationSequenceRepository(dsl, tx);
            JdbcUserConversationSyncPointRepository syncRepo =
                    new JdbcUserConversationSyncPointRepository(dsl, tx);
            // S01：真实适配器原始页、首写竞争、回绕及事务回滚。
            String repairUser = "repair-" + tag;
            List<UserConversationSyncPointRepository.MaxSeqUpdate> repairs = new ArrayList<>();
            for (int i = 0; i < 601; i++) {
                repairs.add(new UserConversationSyncPointRepository.MaxSeqUpdate(
                        repairUser, "g:%04d".formatted(i), 10L));
            }
            repairs.add(new UserConversationSyncPointRepository.MaxSeqUpdate(repairUser, "s:tail", 10L));
            syncRepo.updateMaxSeqBatch(repairs);
            String after = null;
            int scanned = 0;
            for (int page = 0; page < 4; page++) {
                var points = syncRepo.findViewRepairPage(repairUser, after, 200);
                assertThat(points).hasSize(page < 3 ? 200 : 2);
                scanned += points.size();
                after = points.getLast().getConversationId();
            }
            assertThat(scanned).isEqualTo(602);
            assertThat(after).isEqualTo("s:tail");
            assertThat(syncRepo.findViewRepairPage(repairUser, after, 200)).isEmpty();
            var initialRepair = syncRepo.findViewRepairCheckpoint(repairUser);
            try (ExecutorService repairPool = Executors.newFixedThreadPool(2)) {
                List<Callable<Boolean>> races = List.of(
                        () -> syncRepo.compareAndSetViewRepairCheckpoint(repairUser, initialRepair, "g:0199", false),
                        () -> syncRepo.compareAndSetViewRepairCheckpoint(repairUser, initialRepair, "g:0399", false));
                int winners = 0;
                for (Future<Boolean> result : repairPool.invokeAll(races)) {
                    if (result.get()) {
                        winners++;
                    }
                }
                assertThat(winners).isEqualTo(1);
            }
            var advancedRepair = syncRepo.findViewRepairCheckpoint(repairUser);
            assertThat(syncRepo.compareAndSetViewRepairCheckpoint(repairUser, advancedRepair, null, true)).isTrue();
            var wrappedRepair = syncRepo.findViewRepairCheckpoint(repairUser);
            assertThat(wrappedRepair).isEqualTo(
                    new UserConversationSyncPointRepository.ViewRepairCheckpoint(1L, null, 2L));
            assertThat(syncRepo.compareAndSetViewRepairCheckpoint(repairUser, initialRepair, "g:stale", false)).isFalse();
            assertThat(syncRepo.compareAndSetViewRepairCheckpoint(repairUser, advancedRepair, "g:stale", false)).isFalse();
            assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                assertThat(syncRepo.compareAndSetViewRepairCheckpoint(repairUser, wrappedRepair, "g:rollback", false)).isTrue();
                throw new IllegalStateException("rollback repair checkpoint");
            })).isInstanceOf(IllegalStateException.class);
            assertThat(syncRepo.findViewRepairCheckpoint(repairUser)).isEqualTo(wrappedRepair);
            syncRepo.updateMaxSeq(repairUser, "g:0000a", 11L);
            assertThat(syncRepo.findViewRepairPage(repairUser, null, 200))
                    .extracting(point -> point.getConversationId()).contains("g:0000a");
            JdbcDeviceConversationDeliveryRepository deliveryRepo =
                    new JdbcDeviceConversationDeliveryRepository(dsl, tx);
            JdbcGroupFanoutJobStore fanoutStore =
                    new JdbcGroupFanoutJobStore(dsl, tx, 604_800L);
            JdbcConversationVersionLogRepository versionRepo =
                    new JdbcConversationVersionLogRepository(dsl, tx);

            ExecutorService pool = Executors.newFixedThreadPool(16);
            try {
                String stressConvId = "g:stress_" + tag;
                List<Callable<List<Long>>> seqTasks = new ArrayList<>();
                for (int i = 0; i < 32; i++) {
                    final int worker = i;
                    seqTasks.add(() -> {
                        List<HistoryCommitInput> batch = new ArrayList<>(5);
                        for (int j = 0; j < 5; j++) {
                            String clientId = "c-" + worker + "-" + j;
                            Message msg = buildMessage(
                                    "u" + worker,
                                    clientId,
                                    "srv-" + tag + "-" + worker + "-" + j,
                                    ("body-" + worker + "-" + j).getBytes(StandardCharsets.UTF_8));
                            batch.add(new HistoryCommitInput(
                                    j, stressConvId, MessageSendFingerprint.payload(msg), msg, 1L, false));
                        }
                        return historyRepo.commitBatch(batch).stream()
                                .map(HistoryCommitResult::seq)
                                .toList();
                    });
                }
                Set<Long> allocatedSeqs = new HashSet<>();
                for (Future<List<Long>> f : pool.invokeAll(seqTasks)) {
                    allocatedSeqs.addAll(f.get());
                }
                assertThat(allocatedSeqs).hasSize(160);
                assertThat(historyRepo.findCommittedMaxSeq(stressConvId)).isEqualTo(160L);
                assertThat(seqRepo.getMaxSeq(stressConvId)).isEqualTo(160L);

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
            dsl.update(IM_CONTROL_EVENT)
                    .set(IM_CONTROL_EVENT.EXPIRES_AT, System.currentTimeMillis() - 1_000L)
                    .where(IM_CONTROL_EVENT.CONVERSATION_ID.eq(convId))
                    .execute();
            JdbcStorageRetentionCleaner cleaner = new JdbcStorageRetentionCleaner(fanoutStore, versionRepo, controlRepo);
            JdbcStorageRetentionScheduler scheduler = new JdbcStorageRetentionScheduler(
                    cleaner, null, false, 60_000L, 2, 5_000L, 86_400_000L);
            JdbcStorageRetentionCleaner.CleanupSummary summary = scheduler.runCycleSafely();
            assertThat(summary.deletedControlEvents()).isGreaterThanOrEqualTo(4);
        }
    }

    private static Message buildMessage(
            String senderId,
            String clientMsgId,
            String serverMsgId,
            byte[] content) {
        Message message = new Message();
        message.setSenderId(senderId);
        message.setSenderNickName(senderId);
        message.setClientMsgId(clientMsgId);
        message.setServerMsgId(serverMsgId);
        message.setChatType(ChatType.GROUP);
        message.setContentType(ContentType.TEXT);
        message.setContent(content);
        message.setSendTime(1_000L);
        message.setCreateTime(1_000L);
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
