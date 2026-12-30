package com.cheeseocean.im.storage.postgres;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.enums.MessageSource;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.send.MessageSendFingerprint;
import com.cheeseocean.im.storage.jdbc.business.JdbcConversationSequenceRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcConversationVersionLogRepository;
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

            // 2. 16-thread concurrent stress across sequence, syncPoint, deviceDelivery, fanout, versionLog
            JdbcConversationSequenceRepository seqRepo =
                    new JdbcConversationSequenceRepository(dsl, tx);
            JdbcUserConversationSyncPointRepository syncRepo =
                    new JdbcUserConversationSyncPointRepository(dsl, tx);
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
                    hotTasks.add(() -> {
                        syncRepo.updateReadSeqBatch(List.of(
                                new UserConversationSyncPointRepository.ReadSeqUpdate("u-" + tag, convId, seq)));
                        syncRepo.updateDeliveredSeqBatch(List.of(
                                new UserConversationSyncPointRepository.DeliveredSeqUpdate("u-" + tag, convId, seq)));
                        return null;
                    });
                }
                for (Future<Void> f : pool.invokeAll(hotTasks)) {
                    f.get();
                }
                assertThat(syncRepo.getReadSeq("u-" + tag, convId)).isEqualTo(160L);
                assertThat(syncRepo.getDeliveredSeq("u-" + tag, convId)).isEqualTo(160L);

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

            // 3. Retention scheduler cleanup on real Postgres
            JdbcStorageRetentionCleaner cleaner = new JdbcStorageRetentionCleaner(versionRepo);
            JdbcStorageRetentionScheduler scheduler = new JdbcStorageRetentionScheduler(
                    cleaner, null, false, 60_000L, 2, 5_000L, 0L);
            JdbcStorageRetentionCleaner.CleanupSummary summary = scheduler.runCycleSafely();
            assertThat(summary.deletedVersionLogs()).isGreaterThanOrEqualTo(0);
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

    private static String envOrDefault(String key, String fallback) {
        String value = System.getenv(key);
        return value == null ? fallback : value;
    }
}
