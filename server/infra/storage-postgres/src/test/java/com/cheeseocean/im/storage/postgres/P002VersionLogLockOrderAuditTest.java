package com.cheeseocean.im.storage.postgres;

import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository.VersionLogEntry;
import com.cheeseocean.im.storage.jdbc.business.JdbcConversationVersionLogRepository;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcDataSourceFactory;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.jooq.DSLContext;
import org.jooq.ExecuteContext;
import org.jooq.ExecuteListener;
import org.jooq.impl.DefaultExecuteListenerProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-02 首次上线独立验收探针：验证跨会话批量版本日志对版本游标行的加锁顺序满足严格升序。
 *
 * @author xxxcrel
 */
class P002VersionLogLockOrderAuditTest {

    private HikariDataSource dataSource;
    private DSLContext dsl;
    private TransactionTemplate transactionTemplate;
    private final List<String> lockedOwnersOrder = new ArrayList<>();
    private final List<String> executedCursorSql = new ArrayList<>();
    private final AtomicBoolean failSecondChunkInsert = new AtomicBoolean(false);
    private int logInsertBatchCalls = 0;

    @BeforeEach
    void setUp() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:pg_p002_audit_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH");
        config.setDriverClassName("org.h2.Driver");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(8);
        dataSource = new HikariDataSource(config);
        StorageJdbcDataSourceFactory.initializeSchema(
                dataSource, PostgresSqlDialect.INSTANCE.businessSchemaLocation());

        DSLContext base = StorageJdbcDataSourceFactory.createDslContext(
                dataSource, PostgresSqlDialect.INSTANCE, 10);
        ExecuteListener sqlRecorder = new ExecuteListener() {
            @Override
            public void executeStart(ExecuteContext ctx) {
                String sql = ctx.sql();
                if (sql == null) {
                    return;
                }
                String lower = sql.toLowerCase(Locale.ROOT);
                if (lower.contains("im_conversation_version_log")
                        && (lower.startsWith("insert ") || lower.startsWith("merge "))
                        && failSecondChunkInsert.get() && ++logInsertBatchCalls == 2) {
                    throw new IllegalStateException("Injected failure on chunk 2 version log insert");
                }
            }

            @Override
            public void renderEnd(ExecuteContext ctx) {
                String sql = ctx.sql();
                if (sql == null) {
                    return;
                }
                String lower = sql.toLowerCase(Locale.ROOT);
                boolean isCursorLockSql = lower.contains("im_conversation_version_cursor")
                        && (lower.startsWith("update ") || lower.contains("for update"));
                if (!isCursorLockSql || ctx.query() == null) {
                    return;
                }
                executedCursorSql.add(lower);
                for (Object val : ctx.query().getBindValues()) {
                    if (val instanceof String s && (s.startsWith("u") || s.startsWith("owner_"))) {
                        lockedOwnersOrder.add(s);
                    }
                }
            }
        };
        dsl = base.configuration()
                .derive(new DefaultExecuteListenerProvider(sqlRecorder))
                .dsl();
        transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void probeD4AppendBatchEntriesMustAcquireCursorLocksInAscendingOwnerOrder() {
        JdbcConversationVersionLogRepository repo =
                new JdbcConversationVersionLogRepository(dsl, transactionTemplate);

        // u1 有 2 条变更，u9 有 1 条变更；另一并发批次可为 u1:1 条、u9:2 条。
        // 必须按确定性 owner_user_id 升序锁齐并更新，杜绝 u9->u1 与 u1->u9 的 AB-BA 死锁。
        repo.appendBatch(List.of(
                new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.INSERT),
                new VersionLogEntry("u1", "s:u1:u9", ConversationVersionOperation.INSERT),
                new VersionLogEntry("u9", "s:u1:u9", ConversationVersionOperation.INSERT)));

        assertTrue(lockedOwnersOrder.size() >= 2, "应记录到 u1 与 u9 的游标加锁 SQL");
        assertEquals(List.of("u1", "u9"), lockedOwnersOrder.subList(0, 2),
                "im_conversation_version_cursor 必须严格按 owner_user_id 升序加锁，禁止先更新 singleDeltaOwners=[u9] 再更新 multiDeltaOwners=[u1]");
    }

    @Test
    void reverseDeltaMixedNewExistingAndMultiChunkShouldLockStrictlyAscendingAndRollbackAtomically() {
        JdbcConversationVersionLogRepository repo =
                new JdbcConversationVersionLogRepository(dsl, transactionTemplate);

        // 预热已有 owner u1 与 u9；u5 为新 owner。
        repo.append("u1", "s:u1:init", ConversationVersionOperation.INSERT);
        repo.append("u9", "s:u9:init", ConversationVersionOperation.INSERT);
        lockedOwnersOrder.clear();
        executedCursorSql.clear();

        // 反向增量：u1 1 条、u5(新) 1 条、u9 2 条，乱序入参仍必须以 ORDER BY owner_user_id ASC FOR UPDATE 升序锁齐。
        repo.appendBatch(List.of(
                new VersionLogEntry("u9", "s:u9:a", ConversationVersionOperation.INSERT),
                new VersionLogEntry("u5", "s:u5:a", ConversationVersionOperation.INSERT),
                new VersionLogEntry("u1", "s:u1:a", ConversationVersionOperation.INSERT),
                new VersionLogEntry("u9", "s:u9:b", ConversationVersionOperation.INSERT)));

        assertTrue(executedCursorSql.stream().anyMatch(sql -> sql.contains("order by") && sql.contains("for update")),
                "必须显式执行 ORDER BY owner_user_id ASC FOR UPDATE 锁定游标行，不依赖 SQL IN 参数顺序");
        assertEquals(List.of("u1", "u5", "u9"), lockedOwnersOrder.subList(0, 3));
        assertEquals(2L, repo.findAnchor("u1").orElseThrow().version());
        assertEquals(1L, repo.findAnchor("u5").orElseThrow().version());
        assertEquals(3L, repo.findAnchor("u9").orElseThrow().version());

        // 超过分片大小（200）：250 个 owner 乱序提交 -> 严格全局升序分片锁齐。
        lockedOwnersOrder.clear();
        List<VersionLogEntry> largeBatch = new ArrayList<>(250);
        for (int i = 250; i >= 1; i--) {
            largeBatch.add(new VersionLogEntry(
                    String.format("owner_%03d", i), "g:big", ConversationVersionOperation.INSERT));
        }
        repo.appendBatch(largeBatch);
        List<String> first250Locked = lockedOwnersOrder.subList(0, 250);
        for (int i = 0; i < 250; i++) {
            assertEquals(String.format("owner_%03d", i + 1), first250Locked.get(i));
        }

        // 第 2 分片写日志失败时，第 1 分片已推进的游标与日志必须随同一事务整体回滚。
        List<VersionLogEntry> failingBatch = new ArrayList<>(250);
        for (int i = 1; i <= 250; i++) {
            failingBatch.add(new VersionLogEntry(
                    String.format("owner_%03d", i), "g:rollback", ConversationVersionOperation.INSERT));
        }
        logInsertBatchCalls = 0;
        failSecondChunkInsert.set(true);
        try {
            assertThrows(IllegalStateException.class, () -> repo.appendBatch(failingBatch));
        } finally {
            failSecondChunkInsert.set(false);
        }
        assertEquals(1L, repo.findAnchor("owner_001").orElseThrow().version(),
                "第二分片失败后第一分片游标版本必须回滚");
        assertEquals(1L, repo.findAnchor("owner_250").orElseThrow().version());
    }
}
