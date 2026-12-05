package com.cheeseocean.im.postbox.service;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageBlock;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.util.BlockIndexUtil;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证有界 gap repair 分页与精确未读计数委派语义。 */
class HistoryQueryGapRepairTest {

    @Test
    void hugeSeqRangeWithSparseBlocksShouldBoundBlockScansAndPaginateWithoutSkipping() {
        TreeMap<Long, MessageBlock> blocks = new TreeMap<>();
        // 放置 20 个空块（如全部撤回/缺失）+ 远端稀疏有效块，覆盖跨越单次 16 块扫描预算的场景。
        for (long b = 0; b < 20; b++) {
            blocks.put(b, block(b, List.of()));
        }
        blocks.put(22L, block(22L, List.of(slot(2201L), slot(2205L))));
        blocks.put(45L, block(45L, List.of(slot(4501L))));

        AtomicInteger maxBlocksPerCall = new AtomicInteger();
        MessageHistoryRepository repository = mock(MessageHistoryRepository.class);
        when(repository.findBlocksSliceBySeqRange(eq("s:u1:u2"), anyLong(), anyLong(), anyInt()))
                .thenAnswer(inv -> {
                    long beginSeq = inv.getArgument(1);
                    long endSeq = inv.getArgument(2);
                    int maxBlocks = inv.getArgument(3);
                    long startBlock = BlockIndexUtil.blockNo(beginSeq);
                    long endBlock = BlockIndexUtil.blockNo(endSeq);
                    maxBlocksPerCall.accumulateAndGet(maxBlocks, Math::max);
                    List<MessageBlock> matched = new ArrayList<>();
                    boolean hasMore = false;
                    for (Map.Entry<Long, MessageBlock> entry : blocks.subMap(startBlock, true, endBlock, true).entrySet()) {
                        if (matched.size() < maxBlocks) {
                            matched.add(entry.getValue());
                        } else {
                            hasMore = true;
                            break;
                        }
                    }
                    return new MessageHistoryRepository.BlockRangeSlice(matched, hasMore);
                });
        when(repository.findRevokedMutations(org.mockito.ArgumentMatchers.anyList())).thenReturn(List.of());

        HistoryQueryService service = new HistoryQueryService(repository, mock(MessagePreviewResolver.class));
        List<Long> collectedSeqs = new ArrayList<>();
        long cursor = 1L;
        long targetEnd = 1_000_000L;
        int pages = 0;
        boolean sawEmptyNonCompletedPage = false;

        while (cursor <= targetEnd) {
            SeqRangePage page = service.pullMessagesPageBySeqRange("s:u1:u2", cursor, targetEnd, 50);
            pages++;
            assertTrue(page.getScannedBlocks() <= HistoryQueryService.MAX_GAP_REPAIR_BLOCKS);
            page.getMessages().stream().map(Message::getSeq).forEach(collectedSeqs::add);
            if (page.isCompleted()) {
                assertEquals(targetEnd, page.getCoveredEndSeq());
                break;
            }
            if (page.getMessages().isEmpty()) {
                sawEmptyNonCompletedPage = true;
            }
            assertTrue(page.getCoveredEndSeq() >= cursor, "分页必须单调推进，禁止死循环");
            assertTrue(page.getNextBeginSeq() > page.getCoveredEndSeq());
            cursor = page.getNextBeginSeq();
            assertTrue(pages < 10, "分页应在有界步数内收敛");
        }

        assertTrue(sawEmptyNonCompletedPage);
        assertTrue(maxBlocksPerCall.get() <= HistoryQueryService.MAX_GAP_REPAIR_BLOCKS);
        assertEquals(List.of(2201L, 2205L, 4501L), collectedSeqs);
    }

    @Test
    void pullMessagesPageShouldCapLimitAtMaxPullLimit() {
        List<MessageSlot> slots = new ArrayList<>();
        for (long seq = 1L; seq <= 250L; seq++) {
            slots.add(slot(seq));
        }
        List<MessageBlock> blocks = List.of(
                block(0L, slots.subList(0, 100)),
                block(1L, slots.subList(100, 200)),
                block(2L, slots.subList(200, 250)));

        MessageHistoryRepository repository = mock(MessageHistoryRepository.class);
        when(repository.findBlocksSliceBySeqRange(eq("s:u1:u2"), eq(1L), eq(250L), anyInt()))
                .thenReturn(new MessageHistoryRepository.BlockRangeSlice(blocks, false));
        when(repository.findRevokedMutations(org.mockito.ArgumentMatchers.anyList())).thenReturn(List.of());

        HistoryQueryService service = new HistoryQueryService(repository, mock(MessagePreviewResolver.class));
        SeqRangePage page = service.pullMessagesPageBySeqRange("s:u1:u2", 1L, 250L, 10_000);

        assertEquals(HistoryQueryService.MAX_PULL_LIMIT, page.getMessages().size());
        assertEquals(200L, page.getCoveredEndSeq());
        assertEquals(201L, page.getNextBeginSeq());
        assertFalse(page.isCompleted());
    }

    @Test
    void countUnreadMessagesShouldShortCircuitWhenCaughtUpAndDelegateOtherwise() {
        MessageHistoryRepository repository = mock(MessageHistoryRepository.class);
        when(repository.countUnreadMessages("g:crew", "u1", 5L, 20L)).thenReturn(4L);
        HistoryQueryService service = new HistoryQueryService(repository, mock(MessagePreviewResolver.class));

        assertEquals(0L, service.countUnreadMessages("g:crew", "u1", 20L, 20L));
        verify(repository, never()).countUnreadMessages("g:crew", "u1", 20L, 20L);
        assertEquals(4L, service.countUnreadMessages("g:crew", "u1", 5L, 20L));
    }

    private static MessageBlock block(long blockNo, List<MessageSlot> slots) {
        MessageBlock block = new MessageBlock();
        block.setConversationId("s:u1:u2");
        block.setBlockNo(blockNo);
        block.setStartSeq(blockNo * BlockIndexUtil.BLOCK_SIZE + 1L);
        block.setEndSeq((blockNo + 1L) * BlockIndexUtil.BLOCK_SIZE);
        block.setMessages(slots);
        return block;
    }

    private static MessageSlot slot(long seq) {
        MessageSlot slot = new MessageSlot();
        slot.setSeq(seq);
        slot.setServerMsgId("srv-" + seq);
        slot.setSenderId("u2");
        slot.setReceiverId("u1");
        slot.setSessionType(ChatType.PRIVATE.getCode());
        slot.setContentType(ContentType.TEXT.getCode());
        slot.setContent(("m-" + seq).getBytes());
        return slot;
    }
}
