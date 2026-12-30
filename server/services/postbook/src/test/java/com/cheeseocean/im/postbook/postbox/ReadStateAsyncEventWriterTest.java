package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.CommandType;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ReadStateAsyncEventWriter} 微批合并与尽力在线直推单元测试。
 *
 * @author xxxcrel
 */
class ReadStateAsyncEventWriterTest {

    @Test
    @SuppressWarnings("unchecked")
    void highFrequencyReadsShouldCoalesceToHighestReadSeqAndDispatchSingleBatch() {
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(dispatcher.dispatchBatch(anyList())).thenReturn(List.of(true, true, true));

        ReadStateAsyncEventWriter writer = ReadStateAsyncEventWriter.batchedForTest(
                dispatcher, 1, 64, 64);

        long before = System.currentTimeMillis();
        writer.enqueue("u1", "s:u1:u2", 5L, "read:u1:s:u1:u2:5", List.of("u1", "u2"));
        writer.enqueue("u1", "s:u1:u2", 12L, "read:u1:s:u1:u2:12", List.of("u1", "u2"));
        writer.enqueue("u1", "s:u1:u2", 9L, "read:u1:s:u1:u2:9", List.of("u1", "u2"));
        writer.enqueue("u2", "g:crew", 20L, "read:u2:g:crew:20", List.of("u2"));
        verifyNoInteractions(dispatcher);
        writer.shutdown();
        long after = System.currentTimeMillis();

        ArgumentCaptor<List<ControlNotificationReq>> captor = ArgumentCaptor.forClass(List.class);
        verify(dispatcher, times(1)).dispatchBatch(captor.capture());
        verify(dispatcher, never()).dispatch(org.mockito.ArgumentMatchers.any());

        List<ControlNotificationReq> sent = captor.getValue();
        assertEquals(3, sent.size());

        ControlNotificationReq privateSelf = sent.get(0);
        assertEquals("u1", privateSelf.getUserId());
        assertEquals("read:u1:s:u1:u2:12:u1", privateSelf.getDeliveryId());
        assertEquals(CommandType.CHAT_READ, privateSelf.getEnvelope().getCommand());
        assertEquals("read:u1:s:u1:u2:12", privateSelf.getEnvelope().getRequestId());
        Map<?, ?> privateBody = assertInstanceOf(Map.class, privateSelf.getEnvelope().getBody());
        assertEquals("s:u1:u2", privateBody.get("conversationId"));
        assertEquals("u1", privateBody.get("readerId"));
        assertEquals(12L, privateBody.get("readSeq"));
        long updatedAt = (Long) privateBody.get("updatedAt");
        assertTrue(updatedAt >= before && updatedAt <= after);

        ControlNotificationReq privatePeer = sent.get(1);
        assertEquals("u2", privatePeer.getUserId());
        assertEquals("read:u1:s:u1:u2:12:u2", privatePeer.getDeliveryId());

        ControlNotificationReq groupSelf = sent.get(2);
        assertEquals("u2", groupSelf.getUserId());
        assertEquals("read:u2:g:crew:20:u2", groupSelf.getDeliveryId());
    }

    @Test
    void dispatchFailureShouldBeSwallowedWithoutThrowingOrRetrying() {
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(dispatcher.dispatchBatch(anyList())).thenThrow(new IllegalStateException("gateway unavailable"));

        ReadStateAsyncEventWriter writer = ReadStateAsyncEventWriter.batchedForTest(
                dispatcher, 1, 16, 16);
        writer.enqueue("u1", "s:u1:u2", 7L, "read:u1:s:u1:u2:7", List.of("u1", "u2"));

        assertDoesNotThrow(writer::shutdown);
        verify(dispatcher, times(1)).dispatchBatch(anyList());
    }

    @Test
    void invalidOrEmptyTargetTasksShouldBeIgnored() {
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        ReadStateAsyncEventWriter writer = ReadStateAsyncEventWriter.directForTest(dispatcher);

        writer.enqueue("", "s:u1:u2", 5L, "read:1", List.of("u2"));
        writer.enqueue("u1", " ", 5L, "read:2", List.of("u2"));
        writer.enqueue("u1", "s:u1:u2", 0L, "read:3", List.of("u2"));
        writer.enqueue("u1", "s:u1:u2", 5L, "read:4", List.of());
        writer.enqueue("u1", "s:u1:u2", 5L, "read:5", null);

        verifyNoInteractions(dispatcher);
    }
}
