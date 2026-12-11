package com.cheeseocean.im.business.service.conversation;

import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;

/**
 * 会话 seq 四级读取与已读水位读取辅助类。
 *
 * <p>按 Redis 用户热态 → Mongo 用户同步位点 → Redis 会话热态 → Mongo 会话序列表的顺序
 * 回退解析用户可见 maxSeq，统一同步、已读与送达三条链路的边界语义。</p>
 *
 * @author xxxcrel
 */
final class ConversationSeqResolver {

    private ConversationSeqResolver() {
    }

    /**
     * 解析指定用户在会话内的当前最大可见 seq（结果恒 {@code >= 0}）。
     */
    static long resolveUserMaxSeq(
            ConversationStateStore conversationStateStore,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationSequenceRepository conversationSequenceRepository,
            String userId,
            String conversationId) {
        Long hotUserMaxSeq = conversationStateStore.getUserMaxSeq(userId, conversationId);
        if (hotUserMaxSeq != null && hotUserMaxSeq > 0) {
            return hotUserMaxSeq;
        }
        long persistedUserMaxSeq = syncPointRepository.getMaxSeq(userId, conversationId);
        if (persistedUserMaxSeq > 0) {
            return persistedUserMaxSeq;
        }
        Long hotConversationMaxSeq = conversationStateStore.getConversationMaxSeq(conversationId);
        if (hotConversationMaxSeq != null && hotConversationMaxSeq > 0) {
            return hotConversationMaxSeq;
        }
        return Math.max(0L, conversationSequenceRepository.getMaxSeq(conversationId));
    }

    /**
     * 解析指定用户在会话内的当前已读水位（优先 Redis 热态，回退 Mongo 同步位点）。
     */
    static long resolveReadSeq(
            ConversationStateStore conversationStateStore,
            UserConversationSyncPointRepository syncPointRepository,
            String userId,
            String conversationId) {
        Long hotReadSeq = conversationStateStore.getUserReadSeq(userId, conversationId);
        if (hotReadSeq != null && hotReadSeq > 0) {
            return hotReadSeq;
        }
        return syncPointRepository.getReadSeq(userId, conversationId);
    }
}
