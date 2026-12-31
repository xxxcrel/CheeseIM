package com.cheeseocean.im.common.core.store.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.conversation.DeliveryStateService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.DeliveryAckCommand;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.ReadAckCommand;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.business.repository.BlacklistRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.business.repository.UserRepository;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证送达/已读批量契约接口默认回退实现与命令 DTO 的位置对齐语义。
 *
 * @author xxxcrel
 */
class BatchContractDefaultsTest {

    @Test
    void deliveryAndReadServicesDefaultBatchShouldPreservePositionsAndNulls() {
        DeliveryStateService deliveryService = (userId, deviceId, conversationId, maxDeliveredSeq, opId) -> {
            if (maxDeliveredSeq <= 0L) {
                return null;
            }
            DeliverySeqUpdate update = new DeliverySeqUpdate();
            update.setRecipientUserId(userId);
            update.setDeviceId(deviceId);
            update.setConversationId(conversationId);
            update.setDeliveredSeq(maxDeliveredSeq);
            update.setChanged(true);
            return update;
        };

        assertTrue(deliveryService.acknowledgeBatch(null).isEmpty());
        assertTrue(deliveryService.acknowledgeBatch(List.of()).isEmpty());

        List<DeliverySeqUpdate> deliveryResults = deliveryService.acknowledgeBatch(Arrays.asList(
                new DeliveryAckCommand("u1", "d1", "s:u1:u2", 10L, "op-1"),
                null,
                new DeliveryAckCommand("u1", "d1", "s:u1:u3", 0L, "op-2")));
        assertEquals(3, deliveryResults.size());
        assertEquals(10L, deliveryResults.get(0).getDeliveredSeq());
        assertEquals("d1", deliveryResults.get(0).getDeviceId());
        assertNull(deliveryResults.get(1));
        assertNull(deliveryResults.get(2));

        ReadStateService readService = (userId, conversationId, readSeq) -> {
            if (readSeq <= 0L) {
                return null;
            }
            ReadSeqUpdate update = new ReadSeqUpdate();
            update.setReaderUserId(userId);
            update.setConversationId(conversationId);
            update.setReadSeq(readSeq);
            update.setChanged(true);
            return update;
        };

        assertTrue(readService.acknowledgeBatch(null).isEmpty());
        assertTrue(readService.acknowledgeBatch(List.of()).isEmpty());

        List<ReadSeqUpdate> readResults = readService.acknowledgeBatch(Arrays.asList(
                new ReadAckCommand("u1", "s:u1:u2", 20L),
                null,
                new ReadAckCommand("u1", "s:u1:u3", -1L)));
        assertEquals(3, readResults.size());
        assertEquals(20L, readResults.get(0).getReadSeq());
        assertNull(readResults.get(1));
        assertNull(readResults.get(2));
    }

    @Test
    void deliveryAndConversationStoresDefaultBatchShouldDelegatePositionally() {
        DeliveryStateStore deliveryStore = new DeliveryStateStore() {
            @Override
            public AdvanceResult advanceFromPersisted(
                    String userId, String conversationId, long boundedSeq, long persistedSeq) {
                return new AdvanceResult(Math.max(boundedSeq, persistedSeq), boundedSeq > persistedSeq, false);
            }

            @Override
            public AdvanceResult advanceIfPresent(String userId, String conversationId, long boundedSeq) {
                return "warm".equals(conversationId) ? new AdvanceResult(boundedSeq, true, false) : null;
            }
        };

        assertTrue(deliveryStore.advanceIfPresentBatch(null).isEmpty());
        List<DeliveryStateStore.AdvanceResult> presentResults = deliveryStore.advanceIfPresentBatch(Arrays.asList(
                new DeliveryStateStore.DeliveryAdvanceInput("u1", "warm", 9L),
                null,
                new DeliveryStateStore.DeliveryAdvanceInput("u1", "cold", 9L)));
        assertEquals(3, presentResults.size());
        assertEquals(new DeliveryStateStore.AdvanceResult(9L, true, false), presentResults.get(0));
        assertNull(presentResults.get(1));
        assertNull(presentResults.get(2));

        List<DeliveryStateStore.AdvanceResult> persistedResults = deliveryStore.advanceFromPersistedBatch(Arrays.asList(
                new DeliveryStateStore.DeliveryPersistedAdvanceInput("u1", "c1", 12L, 8L),
                null));
        assertEquals(2, persistedResults.size());
        assertEquals(new DeliveryStateStore.AdvanceResult(12L, true, false), persistedResults.get(0));
        assertNull(persistedResults.get(1));

        ConversationStateStore convStore = new ConversationStateStore() {
            @Override
            public void setConversationMaxSeq(String conversationId, long seq) {
            }

            @Override
            public Long getConversationMaxSeq(String conversationId) {
                return null;
            }

            @Override
            public Long getUserReadSeq(String userId, String conversationId) {
                return null;
            }

            @Override
            public ReadState advanceReadSeqIfPresent(
                    String userId, String conversationId, long requestedReadSeq, long knownMaxSeq) {
                return "warm".equals(conversationId)
                        ? new ReadState(requestedReadSeq, (int) (knownMaxSeq - requestedReadSeq), true)
                        : null;
            }

            @Override
            public ReadState advanceReadSeqOnly(
                    String userId,
                    String conversationId,
                    long requestedReadSeq,
                    long knownReadSeq,
                    long knownMaxSeq) {
                long next = Math.max(requestedReadSeq, knownReadSeq);
                return new ReadState(next, (int) Math.max(0L, knownMaxSeq - next), next > knownReadSeq);
            }
        };

        assertTrue(convStore.advanceReadSeqIfPresentBatch(List.of()).isEmpty());
        List<ConversationStateStore.ReadState> readPresent = convStore.advanceReadSeqIfPresentBatch(Arrays.asList(
                new ConversationStateStore.ReadAdvanceIfPresentInput("u1", "warm", 7L, 10L),
                null,
                new ConversationStateStore.ReadAdvanceIfPresentInput("u1", "cold", 7L, 10L)));
        assertEquals(3, readPresent.size());
        assertEquals(new ConversationStateStore.ReadState(7L, 3, true), readPresent.get(0));
        assertNull(readPresent.get(1));
        assertNull(readPresent.get(2));

        List<ConversationStateStore.ReadState> readOnly = convStore.advanceReadSeqOnlyBatch(Arrays.asList(
                new ConversationStateStore.ReadAdvanceOnlyInput("u1", "c1", 9L, 5L, 12L),
                null));
        assertEquals(2, readOnly.size());
        assertEquals(new ConversationStateStore.ReadState(9L, 3, true), readOnly.get(0));
        assertNull(readOnly.get(1));
    }

    @Test
    void permissionServiceAndRepositoriesDefaultBatchMethodsShouldDelegateCleanly() {
        MessageSendPermissionService permService = request ->
                "u_blocked".equals(request.getSenderId())
                        ? MessageSendPermissionResult.blocked(0, 0)
                        : MessageSendPermissionResult.allow(0, 2);

        assertTrue(permService.checkBatch(null).isEmpty());
        assertTrue(permService.checkBatch(List.of()).isEmpty());
        MessageSendPermissionRequest r1 = new MessageSendPermissionRequest();
        r1.setSenderId("u_ok");
        r1.setReceiverId("u2");
        r1.setConversationId("s:u2:u_ok");
        MessageSendPermissionRequest r2 = new MessageSendPermissionRequest();
        r2.setSenderId("u_blocked");
        r2.setReceiverId("u2");
        r2.setConversationId("s:u2:u_blocked");
        List<MessageSendPermissionResult> permResults = permService.checkBatch(Arrays.asList(r1, null, r2));
        assertEquals(3, permResults.size());
        assertFalse(permResults.get(0).isBlockedByReceiver());
        assertEquals(2, permResults.get(0).getConversationReceiveOption());
        assertNull(permResults.get(1));
        assertTrue(permResults.get(2).isBlockedByReceiver());

        BlacklistRepository blacklistRepo = mock(BlacklistRepository.class, CALLS_REAL_METHODS);
        when(blacklistRepo.isBlocked("u1", "u2")).thenReturn(true);
        when(blacklistRepo.isBlocked("u2", "u1")).thenReturn(false);
        Set<BlacklistRepository.BlockPair> blockedPairs = blacklistRepo.findBlockedPairs(Arrays.asList(
                new BlacklistRepository.BlockPair("u1", "u2"),
                new BlacklistRepository.BlockPair("u2", "u1"),
                new BlacklistRepository.BlockPair(" ", "u2"),
                null));
        assertEquals(Set.of(new BlacklistRepository.BlockPair("u1", "u2")), blockedPairs);

        UserRepository userRepo = mock(UserRepository.class, CALLS_REAL_METHODS);
        when(userRepo.getGlobalReceiveOption("u1")).thenReturn(2);
        when(userRepo.getGlobalReceiveOption("u2")).thenReturn(1);
        Map<String, Integer> receiveOpts = userRepo.getGlobalReceiveOptionsBatch(Arrays.asList("u1", "u2", "u1", "", null));
        assertEquals(Map.of("u1", 2, "u2", 1), receiveOpts);

        UserConversationRepository convRepo = mock(UserConversationRepository.class, CALLS_REAL_METHODS);
        when(convRepo.findByIds(anyString(), anyList())).thenAnswer(invocation -> {
            String owner = invocation.getArgument(0);
            List<String> convIds = invocation.getArgument(1);
            return convIds.stream().map(cid -> {
                UserConversation uc = new UserConversation();
                uc.setOwnerUserId(owner);
                uc.setConversationId(cid);
                return uc;
            }).toList();
        });
        List<UserConversation> convs = convRepo.findByKeys(Arrays.asList(
                new UserConversationRepository.ConversationKey("u1", "s:u1:u2"),
                new UserConversationRepository.ConversationKey("u1", "s:u1:u2"),
                new UserConversationRepository.ConversationKey("u2", "s:u1:u2"),
                null));
        assertEquals(2, convs.size());

        UserConversationSyncPointRepository syncRepo = mock(UserConversationSyncPointRepository.class, CALLS_REAL_METHODS);
        when(syncRepo.findByIds(anyString(), anyList())).thenAnswer(invocation -> {
            String owner = invocation.getArgument(0);
            List<String> convIds = invocation.getArgument(1);
            return convIds.stream().map(cid -> {
                UserConversationSyncPoint sp = new UserConversationSyncPoint();
                sp.setUserId(owner);
                sp.setConversationId(cid);
                return sp;
            }).toList();
        });
        List<UserConversationSyncPoint> syncPoints = syncRepo.findByKeys(Arrays.asList(
                new UserConversationRepository.ConversationKey("u1", "s:u1:u2"),
                new UserConversationRepository.ConversationKey("u2", "s:u1:u2"),
                new UserConversationRepository.ConversationKey("u2", " "),
                null));
        assertEquals(2, syncPoints.size());
    }
}
