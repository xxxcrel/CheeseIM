package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.dto.conversation.EnsureSingleConversationRequest;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceTestFactory;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P0-02 首次上线独立验收探针：验证删除水位语义、删后 Redis 失效补偿及零 triggerSeq 防护边界。
 *
 * @author xxxcrel
 */
class P002GreenfieldIndependentAuditTest {

    @Test
    void probeD2DeleteConversationMustNotReadGlobalConvMaxSeqOrSuppressInFlightGroupMessage() {
        var convRepo = new ConversationCreationIdempotencyTest.InMemoryUserConversationRepository(null, null);
        var logRepo = new ConversationCreationIdempotencyTest.InMemoryVersionLogRepository();
        var syncPoints = new ConversationCreationIdempotencyTest.InMemorySyncPointRepository();
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        GroupMemberRepository groupMembers = mock(GroupMemberRepository.class);
        when(groupMembers.existsByGroupAndUser("crew", "u2")).thenReturn(true);

        ConversationServiceImpl service = buildService(
                convRepo, logRepo, syncPoints, stateStore, groupMembers, PostCommitCacheInvalidator.manual());

        // 群 g:crew 初始已有 seq=1，u1/u2 视图均存在且 u2 实收水位为 1。
        service.ensureGroupChatConversations("crew", "g:crew", List.of("u1", "u2"), 1L);
        syncPoints.updateMaxSeq("u2", "g:crew", 1L);
        when(stateStore.getUserMaxSeq("u2", "g:crew")).thenReturn(1L);
        // u1 发送新消息 seq=2：Ingress 已推进全局 conv:maxSeq=2，GROUP_FANOUT 仍在异步在途尚未投递给 u2。
        when(stateStore.getConversationMaxSeq("g:crew")).thenReturn(2L);

        // u2 在仅见过 seq=1 时主动删除 g:crew。
        service.deleteConversation("u2", "g:crew");
        assertNull(convRepo.findOne("u2", "g:crew"));

        // 约束 1 & 2：删除不得借全局 conv:maxSeq 污染 u2 自身已收水位，且随后 GROUP_FANOUT 消费在途新消息 seq=2 时必须重建 u2 视图。
        boolean allReady = service.ensureGroupChatConversations("crew", "g:crew", List.of("u1", "u2"), 2L);
        assertAll(
                () -> assertEquals(1L, syncPoints.getMaxSeq("u2", "g:crew"),
                        "deleteConversation 不应将尚未投递给 u2 的全局 conv:maxSeq=2 写入 u2 的 sync_point.max_seq"),
                () -> assertTrue(allReady, "在途新消息 seq=2 不应被删除水位误判为旧重放而抑制建会话"),
                () -> assertNotNull(convRepo.findOne("u2", "g:crew"), "u2 收到在途新消息 seq=2 前必须重建群会话视图"));
    }

    @Test
    void probeD3DeleteConversationRedisInvalidationFailureMustSchedulePostCommitRetry() {
        var convRepo = new ConversationCreationIdempotencyTest.InMemoryUserConversationRepository(null, null);
        var logRepo = new ConversationCreationIdempotencyTest.InMemoryVersionLogRepository();
        var syncPoints = new ConversationCreationIdempotencyTest.InMemorySyncPointRepository();
        AtomicLong clock = new AtomicLong(1_000L);
        PostCommitCacheInvalidator invalidator = new PostCommitCacheInvalidator(
                100, 5, 100L, 1_000L, clock::get, false);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        GroupMemberRepository groupMembers = mock(GroupMemberRepository.class);

        AtomicReference<String> viewReady = new AtomicReference<>(ConversationStateStore.VIEW_READY_VALUE);
        AtomicBoolean failFirstInvalidate = new AtomicBoolean(true);
        doAnswer(inv -> {
            if (failFirstInvalidate.compareAndSet(true, false)) {
                throw new IllegalStateException("Injected Redis timeout during deleteConversation invalidation");
            }
            viewReady.set("D:recovered");
            return null;
        }).when(stateStore).invalidateConversationViewReady("s:u1:u2");

        ConversationServiceImpl service = buildService(
                convRepo, logRepo, syncPoints, stateStore, groupMembers, invalidator);
        service.ensureSingleChatConversations(List.of(ensureReq("u1", "u2", "s:u1:u2", 2L)));
        when(stateStore.getUserMaxSeq("u2", "s:u1:u2")).thenReturn(2L);

        // 删除事务提交成功，但首次 Redis invalidateConversationViewReady 失败。
        service.deleteConversation("u2", "s:u1:u2");
        assertNull(convRepo.findOne("u2", "s:u1:u2"));

        // Redis 恢复后由 PostCommitCacheInvalidator 执行有界重试补偿，不得遗留 7 天陈旧 "R"。
        clock.addAndGet(500L);
        invalidator.drainAllNow();
        assertNotEquals(ConversationStateStore.VIEW_READY_VALUE, viewReady.get(),
                "删除后 Redis 失效失败必须经 PostCommitCacheInvalidator 补偿收敛，不得留下长期陈旧 R 标记");
    }

    @Test
    void probeD6ZeroTriggerSeqMustFailClosedInsteadOfResurrectingDeletedConversation() {
        var convRepo = new ConversationCreationIdempotencyTest.InMemoryUserConversationRepository(null, null);
        var logRepo = new ConversationCreationIdempotencyTest.InMemoryVersionLogRepository();
        var syncPoints = new ConversationCreationIdempotencyTest.InMemorySyncPointRepository();
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        GroupMemberRepository groupMembers = mock(GroupMemberRepository.class);

        ConversationServiceImpl service = buildService(
                convRepo, logRepo, syncPoints, stateStore, groupMembers, PostCommitCacheInvalidator.manual());

        service.ensureSingleChatConversations(List.of(ensureReq("u1", "u2", "s:u1:u2", 2L)));
        when(stateStore.getUserMaxSeq("u2", "s:u1:u2")).thenReturn(10L);
        service.deleteConversation("u2", "s:u1:u2");
        assertNull(convRepo.findOne("u2", "s:u1:u2"));

        // 消息驱动接口收到未赋值/非法 triggerSeq=0 时必须 fail-closed，不得静默绕过删除水位复活会话。
        EnsureSingleConversationRequest zeroSeqReq = ensureReq("u1", "u2", "s:u1:u2", 0L);
        assertThrows(IllegalArgumentException.class,
                () -> service.ensureSingleChatConversations(List.of(zeroSeqReq)),
                "triggerSeq <= 0 属于非法消息序号，不得以魔法值静默绕过删除防复活保护");
        assertNull(convRepo.findOne("u2", "s:u1:u2"), "非法 triggerSeq=0 不得复活已删除会话");
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static ConversationServiceImpl buildService(
            ConversationCreationIdempotencyTest.InMemoryUserConversationRepository convRepo,
            ConversationCreationIdempotencyTest.InMemoryVersionLogRepository logRepo,
            ConversationCreationIdempotencyTest.InMemorySyncPointRepository syncPoints,
            ConversationStateStore stateStore,
            GroupMemberRepository groupMembers,
            PostCommitCacheInvalidator invalidator) {
        CacheStore cacheStore = mock(CacheStore.class);
        CacheRegion<UserConversation> detailCache = mock(CacheRegion.class);
        CacheRegion<List<String>> listCache = mock(CacheRegion.class);
        when(cacheStore.region(anyString(), any(Class.class), any())).thenReturn(detailCache);
        when(cacheStore.listRegion(anyString(), any(Class.class), any())).thenReturn(listCache);
        when(detailCache.getOrLoad(anyString(), any())).thenAnswer(inv -> {
            java.util.function.Supplier<UserConversation> loader = inv.getArgument(1);
            return loader.get();
        });
        PersistenceTransactionExecutor tx = Runnable::run;
        return ConversationServiceTestFactory.create(
                convRepo,
                logRepo,
                mock(ConversationDeliveryPreferenceRepository.class),
                syncPoints,
                mock(GroupRepository.class),
                stateStore,
                cacheStore,
                ConversationPermissionServiceTestFactory.create(groupMembers),
                tx,
                invalidator,
                System::currentTimeMillis,
                5_000L);
    }

    private static EnsureSingleConversationRequest ensureReq(
            String sender,
            String receiver,
            String convId,
            long triggerSeq) {
        EnsureSingleConversationRequest req = new EnsureSingleConversationRequest();
        req.setSenderId(sender);
        req.setReceiverId(receiver);
        req.setConversationId(convId);
        req.setConversationType(ChatType.PRIVATE.getCode());
        req.setTriggerSeq(triggerSeq);
        return req;
    }
}
