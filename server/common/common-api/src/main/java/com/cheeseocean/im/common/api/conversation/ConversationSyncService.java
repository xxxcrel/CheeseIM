package com.cheeseocean.im.common.api.conversation;

import com.cheeseocean.im.common.api.dto.conversation.ConversationMaxSeqPage;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshotPage;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话消息同步服务。
 *
 * <p>统一承载客户端断线重连、前后台切换和 gap repair 场景下的
 * maxSeq/readSeq 查询与按 seq 范围拉取消息能力。
 *
 * @author xxxcrel
 */
public interface ConversationSyncService {

    /**
     * 查询用户可见会话的当前服务端最大序列号。
     *
     * <p>当 {@code conversationIds} 为空时，返回用户全部会话的最大序列号映射。
     */
    Map<String, Long> getConversationMaxSeqs(String userId, List<String> conversationIds);

    /**
     * 分页查询用户可见会话的最大序列号，同时支持显式 ID 列表与全会话游标续拉。
     */
    default ConversationMaxSeqPage getConversationMaxSeqsPage(
            String userId,
            List<String> conversationIds,
            String cursor,
            int limit) {
        ConversationMaxSeqPage page = new ConversationMaxSeqPage();
        Map<String, Long> all = getConversationMaxSeqs(userId, conversationIds);
        if (all != null) {
            page.setMaxSeqs(new LinkedHashMap<>(all));
        }
        page.setHasMore(false);
        return page;
    }

    /**
     * 按会话维度的 seq 区间拉取历史消息。
     */
    PullMessages pullMessagesBySeqRanges(String userId, List<SeqRangeRequest> ranges, int limitPerConversation);

    /**
     * 查询用户可见会话的 readSeq/maxSeq/unread 快照。
     *
     * <p>当 {@code conversationIds} 为空时，返回用户全部会话的快照映射。
     */
    Map<String, ConversationReadSnapshot> getConversationReadSnapshots(String userId, List<String> conversationIds);

    /**
     * 分页查询用户可见会话的读写水位快照，同时支持显式 ID 列表与全会话游标续拉。
     */
    default ConversationReadSnapshotPage getConversationReadSnapshotsPage(
            String userId,
            List<String> conversationIds,
            String cursor,
            int limit) {
        ConversationReadSnapshotPage page = new ConversationReadSnapshotPage();
        Map<String, ConversationReadSnapshot> all = getConversationReadSnapshots(userId, conversationIds);
        if (all != null) {
            page.setSnapshots(new LinkedHashMap<>(all));
        }
        page.setHasMore(false);
        return page;
    }

    /**
     * 确认用户在指定会话中的已读位点。
     */
    ReadSeqUpdate ackReadSeq(String userId, String conversationId, long readSeq);
}
