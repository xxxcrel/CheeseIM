package com.cheeseocean.im.common.api.message;

import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.HistoryMessage;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.session.SessionPrincipal;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 消息历史查询契约。
 *
 * <p>历史持久化与只读查询统一由 postmaster 提供，下游经此契约访问。
 *
 * @author xxxcrel
 */
public interface MessageHistoryQueryService {

    /**
     * 查询指定会话的最近一页消息，并校验当前会话主体的读取权限。
     */
    List<HistoryMessage> getConversationMessages(SessionPrincipal session, String conversationId, int limit);

    /**
     * 按会话序列区间拉取消息，用于断线同步和 gap repair。
     */
    List<Message> pullMessagesBySeqRange(String conversationId, long beginSeq, long endSeq, int limit);

    /**
     * 按会话序列区间执行有界块扫描，返回消息列表及真实已覆盖区间与续拉位点。
     */
    default SeqRangePage pullMessagesPageBySeqRange(String conversationId, long beginSeq, long endSeq, int limit) {
        return null;
    }

    /**
     * 批量按会话序列区间拉取多会话消息页，将重连同步时的多次串行 RPC 合并为单次调用；
     * 返回 {@code null} 表示实现未覆写批量接口，由调用方回退至单会话查询。
     */
    default Map<String, SeqRangePage> pullMessagesPagesBatch(
            List<SeqRangeRequest> ranges,
            int limitPerConversation,
            int maxTotalMessages) {
        return null;
    }

    /**
     * 统计指定读者在 {@code (afterSeq, upToSeq]} 区间内真实未读收件消息数
     *（排除自身发送、明确不计未读与已撤回消息，且不计 seq 空洞）；返回负数表示当前实现不支持。
     */
    default long countUnreadMessages(String conversationId, String readerUserId, long afterSeq, long upToSeq) {
        return -1L;
    }

    /**
     * 批量统计指定读者在多个会话 {@code (beginSeq, endSeq]} 区间内的真实未读收件消息数，
     * 用于重连读快照冷回源时将多次串行 RPC 合并为单次批量调用。
     */
    default Map<String, Long> countUnreadMessagesBatch(String readerUserId, List<SeqRangeRequest> ranges) {
        if (readerUserId == null || readerUserId.isBlank() || ranges == null || ranges.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> results = new LinkedHashMap<>(ranges.size());
        for (SeqRangeRequest range : ranges) {
            if (range == null || range.getConversationId() == null || range.getConversationId().isBlank()) {
                continue;
            }
            results.put(
                    range.getConversationId(),
                    countUnreadMessages(range.getConversationId(), readerUserId, range.getBeginSeq(), range.getEndSeq()));
        }
        return results;
    }

    /**
     * 批量按 {@code attachmentId} 查询附件所属会话、消息 ID 与撤回态，供媒体下载鉴权使用。
     * 未绑定任何历史消息的附件不在返回 Map 中。
     */
    default Map<String, AttachmentAccessInfo> findAttachmentAccessInfos(Collection<String> attachmentIds) {
        return Map.of();
    }
}
