package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository.VersionLogEntry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ReadStateAsyncEventWriter} 批量版本日志写入与逐条降级隔离单元测试。
 *
 * @author xxxcrel
 */
class ReadStateAsyncEventWriterTest {

    @Test
    @SuppressWarnings("unchecked")
    void multiTaskBatchShouldPersistVersionLogsViaSingleAppendBatchCall() {
        ConversationVersionLogRepository versionLogRepository = mock(ConversationVersionLogRepository.class);
        ConversationControlEventRepository controlEventRepository = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(controlEventRepository.appendBatch(anyList())).thenAnswer(inv -> {
            List<ConversationControlEvent> input = inv.getArgument(0);
            List<ConversationControlEvent> out = new ArrayList<>(input.size());
            for (ConversationControlEvent e : input) {
                e.setDeliveryState(ControlEventDeliveryStateEnum.PENDING);
                out.add(e);
            }
            return out;
        });
        when(dispatcher.dispatchBatch(anyList())).thenReturn(List.of(true, true, true));

        ReadStateAsyncEventWriter writer = ReadStateAsyncEventWriter.batchedForTest(
                versionLogRepository,
                controlEventRepository,
                null,
                new ObjectMapper(),
                dispatcher,
                1,
                64,
                64);

        writer.enqueue("u1", "s:u1:u2", 10L, "read:u1:s:u1:u2:10", List.of("u1", "u2"));
        writer.enqueue("u2", "s:u2:u3", 20L, "read:u2:s:u2:u3:20", List.of("u2"));
        writer.enqueue("u3", "g:crew", 30L, "read:u3:g:crew:30", List.of("u3"));
        writer.shutdown();

        ArgumentCaptor<List<VersionLogEntry>> captor = ArgumentCaptor.forClass(List.class);
        verify(versionLogRepository, times(1)).appendBatch(captor.capture());
        verify(versionLogRepository, never()).appendIdempotent(any(), any(), any(), any());
        assertEquals(List.of(
                new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "read:u1:s:u1:u2:10"),
                new VersionLogEntry("u2", "s:u2:u3", ConversationVersionOperation.READ_STATE_UPDATED, "read:u2:s:u2:u3:20"),
                new VersionLogEntry("u3", "g:crew", ConversationVersionOperation.READ_STATE_UPDATED, "read:u3:g:crew:30")),
                captor.getValue());
        verify(controlEventRepository, times(1)).appendBatch(anyList());
        verify(dispatcher, times(1)).dispatchBatch(anyList());
    }

    @Test
    void singleTaskBatchShouldCallAppendIdempotentDirectlyWithoutAppendBatch() {
        ConversationVersionLogRepository versionLogRepository = mock(ConversationVersionLogRepository.class);
        ConversationControlEventRepository controlEventRepository = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);

        ReadStateAsyncEventWriter writer = ReadStateAsyncEventWriter.batchedForTest(
                versionLogRepository,
                controlEventRepository,
                null,
                new ObjectMapper(),
                dispatcher,
                1,
                64,
                64);

        writer.enqueue("u1", "s:u1:u2", 5L, "read:u1:s:u1:u2:5", List.of("u2"));
        writer.shutdown();

        verify(versionLogRepository, never()).appendBatch(anyList());
        verify(versionLogRepository, times(1)).appendIdempotent(
                "u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "read:u1:s:u1:u2:5");
    }

    @Test
    @SuppressWarnings("unchecked")
    void appendBatchFailureShouldFallbackToPerTaskAppendIdempotentWithoutPoisoningHealthyTasks() {
        ConversationVersionLogRepository versionLogRepository = mock(ConversationVersionLogRepository.class);
        ConversationControlEventRepository controlEventRepository = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);

        doThrow(new IllegalStateException("batch pg conflict"))
                .when(versionLogRepository).appendBatch(anyList());
        when(versionLogRepository.appendIdempotent(
                "u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "read:u1:s:u1:u2:10"))
                .thenReturn(new ConversationVersionLog());
        doThrow(new IllegalStateException("poison task u2"))
                .when(versionLogRepository).appendIdempotent(
                        "u2", "s:u2:u3", ConversationVersionOperation.READ_STATE_UPDATED, "read:u2:s:u2:u3:20");
        when(versionLogRepository.appendIdempotent(
                "u3", "g:crew", ConversationVersionOperation.READ_STATE_UPDATED, "read:u3:g:crew:30"))
                .thenReturn(new ConversationVersionLog());
        when(controlEventRepository.appendBatch(anyList())).thenAnswer(inv -> inv.getArgument(0));
        when(dispatcher.dispatchBatch(anyList())).thenReturn(List.of(true, true));

        ReadStateAsyncEventWriter writer = ReadStateAsyncEventWriter.batchedForTest(
                versionLogRepository,
                controlEventRepository,
                null,
                new ObjectMapper(),
                dispatcher,
                1,
                64,
                64);

        List<ReadStateAsyncEventWriter.ReadEventTask> tasks = List.of(
                new ReadStateAsyncEventWriter.ReadEventTask(
                        "u1", "s:u1:u2", 10L, "read:u1:s:u1:u2:10", List.of("u2"), 0),
                new ReadStateAsyncEventWriter.ReadEventTask(
                        "u2", "s:u2:u3", 20L, "read:u2:s:u2:u3:20", List.of("u3"), 0),
                new ReadStateAsyncEventWriter.ReadEventTask(
                        "u3", "g:crew", 30L, "read:u3:g:crew:30", List.of("u3"), 0));
        writer.flushBatchForTest(tasks, true);

        verify(versionLogRepository, times(1)).appendBatch(anyList());
        verify(versionLogRepository, times(1)).appendIdempotent(
                "u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "read:u1:s:u1:u2:10");
        verify(versionLogRepository, times(1)).appendIdempotent(
                "u2", "s:u2:u3", ConversationVersionOperation.READ_STATE_UPDATED, "read:u2:s:u2:u3:20");
        verify(versionLogRepository, times(1)).appendIdempotent(
                "u3", "g:crew", ConversationVersionOperation.READ_STATE_UPDATED, "read:u3:g:crew:30");

        ArgumentCaptor<List<ConversationControlEvent>> outboxCaptor = ArgumentCaptor.forClass(List.class);
        verify(controlEventRepository, times(1)).appendBatch(outboxCaptor.capture());
        assertEquals(2, outboxCaptor.getValue().size());
        assertEquals(
                List.of("read:u1:s:u1:u2:10", "read:u3:g:crew:30"),
                outboxCaptor.getValue().stream().map(ConversationControlEvent::getEventId).toList());

        ArgumentCaptor<List<ControlNotificationReq>> reqCaptor = ArgumentCaptor.forClass(List.class);
        verify(dispatcher, times(1)).dispatchBatch(reqCaptor.capture());
        assertEquals(2, reqCaptor.getValue().size());
        assertEquals(1, writer.queuedCountForTest());
    }
}
