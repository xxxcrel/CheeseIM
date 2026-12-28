package com.cheeseocean.im.common.core.history;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MessagePullBudget} 共享估算公式、累计预算裁剪与续拉游标回归测试。
 */
class MessagePullBudgetTest {

    @Test
    void estimateMessageBytesShouldFollowFixedFormulaIncludingEmptyAndMultibyteAttributes() {
        assertEquals(0, MessagePullBudget.estimateMessageBytes(null));

        Message empty = msg(1L, new byte[0], Map.of());
        assertEquals(MessagePullBudget.BASE_MESSAGE_BYTES, MessagePullBudget.estimateMessageBytes(empty));

        Map<String, String> attrs = new LinkedHashMap<>();
        attrs.put("k", "你好"); // key.length()=1, value.length()=2 (按 char 长度估算，非 UTF-8 字节)
        attrs.put(null, "abc");
        attrs.put("x", null);
        Message multibyte = msg(2L, new byte[10], attrs);
        assertEquals(256 + 10 + 1 + 2 + 3 + 1, MessagePullBudget.estimateMessageBytes(multibyte));
    }

    @ParameterizedTest
    @CsvSource({
            "532, 2, 12, true, false",   // 恰好等于 2 * (256+10) = 532，不截断
            "531, 1, 10, false, true",   // 少 1 字节，第二条被截断，coveredEndSeq 回退至首条 seq
            "266, 1, 10, false, true",   // 恰好容纳首条，第二条被截断
            "100, 1, 10, false, true"    // 整批首条超预算仍放行以保证进展
    })
    void fitShouldRespectByteBoundaryAndAlwaysAllowFirstMessage(
            int byteBudget,
            int expectedCount,
            long expectedCoveredEnd,
            boolean expectedCompleted,
            boolean expectedTruncatedByBytes) {
        MessagePullBudget.Tracker tracker = new MessagePullBudget.Tracker(10, byteBudget);
        List<Message> raw = List.of(msg(10L, new byte[10], null), msg(11L, new byte[10], null));

        MessagePullBudget.FitResult result = tracker.fit(raw, 10L, 12L, true);

        assertEquals(expectedCount, result.messages().size());
        assertEquals(expectedCoveredEnd, result.coveredEndSeq());
        assertEquals(expectedCoveredEnd + 1L, result.nextBeginSeq());
        assertEquals(expectedCompleted, result.completed());
        assertEquals(expectedTruncatedByBytes, result.truncatedByBytes());
    }

    @Test
    void secondConversationWithNoRemainingBudgetShouldNotAdvancePastFirstMessage() {
        int singleMsgBytes = MessagePullBudget.BASE_MESSAGE_BYTES + 10;
        MessagePullBudget.Tracker tracker = new MessagePullBudget.Tracker(10, singleMsgBytes);

        MessagePullBudget.FitResult first = tracker.fit(List.of(msg(5L, new byte[10], null)), 5L, 8L, true);
        assertEquals(1, first.messages().size());
        assertEquals(8L, first.coveredEndSeq());
        assertTrue(first.completed());
        assertTrue(tracker.isExhaustedBeforeConversation());

        // 若第二会话仍携带消息进入 fit，因总条数 > 0 且超出预算，必须拦截首条并保持 beginSeq - 1 游标。
        MessagePullBudget.FitResult second = tracker.fit(List.of(msg(20L, new byte[0], null)), 20L, 25L, true);
        assertTrue(second.messages().isEmpty());
        assertEquals(19L, second.coveredEndSeq());
        assertEquals(20L, second.nextBeginSeq());
        assertFalse(second.completed());
        assertTrue(second.truncatedByBytes());
        assertEquals(MessagePullBudget.TruncationReason.BYTES, tracker.truncationReason(false));
    }

    @Test
    void emptySparsePageShouldPreserveCoveredEndSeqAndDistinguishDeferredPageAtExactBudget() {
        int singleMsgBytes = MessagePullBudget.BASE_MESSAGE_BYTES + 10;
        MessagePullBudget.Tracker sparseTracker = new MessagePullBudget.Tracker(10, 10_000);
        MessagePullBudget.FitResult sparse = sparseTracker.fit(List.of(), 1L, 1600L, false);
        assertTrue(sparse.messages().isEmpty());
        assertEquals(1600L, sparse.coveredEndSeq());
        assertEquals(1601L, sparse.nextBeginSeq());
        assertFalse(sparse.completed());
        assertFalse(sparseTracker.isTruncatedByBytes());

        MessagePullBudget.Tracker exactTracker = new MessagePullBudget.Tracker(10, singleMsgBytes);
        exactTracker.fit(List.of(msg(1L, new byte[10], null)), 1L, 1L, true);
        SeqRangePage deferred = MessagePullBudget.deferredPage(10L);
        assertEquals(9L, deferred.getCoveredEndSeq());
        assertEquals(10L, deferred.getNextBeginSeq());
        assertFalse(deferred.isCompleted());

        MessagePullBudget.FitResult afterExact = exactTracker.fit(
                deferred.getMessages(), 10L, deferred.getCoveredEndSeq(), deferred.isCompleted());
        assertTrue(afterExact.messages().isEmpty());
        assertEquals(9L, afterExact.coveredEndSeq());
        assertFalse(afterExact.completed());
        assertTrue(exactTracker.isTruncatedByBytes());
        assertEquals(MessagePullBudget.TruncationReason.BYTES, exactTracker.truncationReason(false));
    }

    @Test
    void truncationReasonShouldFollowPriorityOrder() {
        MessagePullBudget.Tracker tracker = new MessagePullBudget.Tracker(1, 10_000);
        tracker.fit(List.of(msg(1L, new byte[0], null)), 1L, 5L, false);
        assertTrue(tracker.isTruncatedByMessages());
        assertEquals(MessagePullBudget.TruncationReason.MESSAGES, tracker.truncationReason(true));
        assertEquals(MessagePullBudget.TruncationReason.CONVERSATIONS,
                new MessagePullBudget.Tracker(10, 10_000).truncationReason(true));
        assertEquals(MessagePullBudget.TruncationReason.NONE,
                new MessagePullBudget.Tracker(10, 10_000).truncationReason(false));
    }

    private static Message msg(long seq, byte[] content, Map<String, String> attributes) {
        Message message = new Message();
        message.setSeq(seq);
        message.setContent(content);
        message.setAttributes(attributes);
        return message;
    }
}
