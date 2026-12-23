package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postmaster.service.UserMaxSeqPersistenceWriter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code INGRESS} 历史提交成功后的热状态推进协作者。
 *
 * <p>负责单聊用户 {@code maxSeq}/未读数与 {@link UserMaxSeqPersistenceWriter} 异步写回，
 * 以及全会话（含带成员版本的群会话）热发布进度推进；严格在历史落盘与会话视图维护之后执行。</p>
 *
 * @author xxxcrel
 */
@Component
@RequiredArgsConstructor
class IngressHotStateUpdater {

    private final ConversationStateStore conversationStateStore;
    private final UserMaxSeqPersistenceWriter userMaxSeqPersistenceWriter;

    record ConversationMessageBatch(
            String conversationId,
            long beginSeq,
            long endSeq,
            List<Message> messages) {
    }

    private record UserConvKey(
            String userId,
            String conversationId) {
    }

    private static final class PendingUserAdvance {
        long minBatchSeq;
        long maxSeq;
        final List<Long> unreadSeqs = new ArrayList<>();

        PendingUserAdvance(long minBatchSeq, long maxSeq) {
            this.minBatchSeq = minBatchSeq;
            this.maxSeq = maxSeq;
        }
    }

    /**
     * 推进用户个人热 {@code maxSeq}/未读增量与会话已发布热进度。
     */
    void advanceHotState(List<ConversationMessageBatch> batches, boolean batchMode) {
        if (batches == null || batches.isEmpty()) {
            return;
        }
        Map<UserConvKey, PendingUserAdvance> mergedUserAdvances = new LinkedHashMap<>();
        Map<String, ConversationStateStore.PublishedProgress> convPublished = new LinkedHashMap<>();
        boolean hasVersionedGroupPublish = false;

        for (ConversationMessageBatch batch : batches) {
            if (batch == null || batch.messages() == null || batch.messages().isEmpty()) {
                continue;
            }
            collectDirectUserState(batch, mergedUserAdvances);
            for (Message msg : batch.messages()) {
                if (msg == null || msg.getSeq() == null || msg.getSeq() <= 0L) {
                    continue;
                }
                long membershipVersion = msg.getChatType() == ChatType.GROUP
                        ? Math.max(0L, msg.getMembershipVersion())
                        : 0L;
                if (membershipVersion > 0L) {
                    hasVersionedGroupPublish = true;
                }
                ConversationStateStore.PublishedProgress candidate =
                        new ConversationStateStore.PublishedProgress(msg.getSeq(), membershipVersion);
                convPublished.merge(batch.conversationId(), candidate, (left, right) -> {
                    if (right.seq() > left.seq()) {
                        return right;
                    }
                    if (right.seq() == left.seq() && right.membershipVersion() > left.membershipVersion()) {
                        return right;
                    }
                    return left;
                });
            }
        }

        flushUserAdvances(mergedUserAdvances, batchMode);
        flushConversationPublished(convPublished, hasVersionedGroupPublish);
    }

    private void flushUserAdvances(
            Map<UserConvKey, PendingUserAdvance> mergedUserAdvances,
            boolean batchMode) {
        if (conversationStateStore == null || userMaxSeqPersistenceWriter == null || mergedUserAdvances.isEmpty()) {
            return;
        }
        List<ConversationStateStore.UserMaxSeqAdvance> userAdvances = new ArrayList<>(mergedUserAdvances.size());
        for (Map.Entry<UserConvKey, PendingUserAdvance> entry : mergedUserAdvances.entrySet()) {
            UserConvKey key = entry.getKey();
            PendingUserAdvance pending = entry.getValue();
            List<Long> sortedUnread = pending.unreadSeqs.stream().distinct().sorted().toList();
            userAdvances.add(new ConversationStateStore.UserMaxSeqAdvance(
                    key.userId(),
                    key.conversationId(),
                    pending.maxSeq,
                    pending.minBatchSeq,
                    sortedUnread));
        }
        if (!batchMode) {
            for (ConversationStateStore.UserMaxSeqAdvance advance : userAdvances) {
                conversationStateStore.advanceUserMaxSeq(
                        advance.userId(),
                        advance.conversationId(),
                        advance.maxSeq(),
                        advance.minBatchSeq(),
                        advance.unreadSeqs());
                userMaxSeqPersistenceWriter.enqueue(advance.userId(), advance.conversationId(), advance.maxSeq());
            }
        } else {
            conversationStateStore.advanceUserMaxSeqBatch(userAdvances);
            for (ConversationStateStore.UserMaxSeqAdvance advance : userAdvances) {
                userMaxSeqPersistenceWriter.enqueue(advance.userId(), advance.conversationId(), advance.maxSeq());
            }
        }
    }

    private void flushConversationPublished(
            Map<String, ConversationStateStore.PublishedProgress> convPublished,
            boolean hasVersionedGroupPublish) {
        if (conversationStateStore == null || convPublished.isEmpty()) {
            return;
        }
        if (hasVersionedGroupPublish) {
            if (convPublished.size() == 1) {
                Map.Entry<String, ConversationStateStore.PublishedProgress> single =
                        convPublished.entrySet().iterator().next();
                conversationStateStore.advanceConversationPublished(
                        single.getKey(),
                        single.getValue().seq(),
                        single.getValue().membershipVersion());
            } else {
                conversationStateStore.advanceConversationPublishedBatch(convPublished);
            }
            return;
        }
        if (convPublished.size() == 1) {
            Map.Entry<String, ConversationStateStore.PublishedProgress> single =
                    convPublished.entrySet().iterator().next();
            conversationStateStore.setConversationMaxSeq(single.getKey(), single.getValue().seq());
            return;
        }
        Map<String, Long> plainMaxSeqs = new LinkedHashMap<>(convPublished.size());
        convPublished.forEach((convId, progress) -> plainMaxSeqs.put(convId, progress.seq()));
        conversationStateStore.setConversationMaxSeqBatch(plainMaxSeqs);
    }

    private static void collectDirectUserState(
            ConversationMessageBatch batch,
            Map<UserConvKey, PendingUserAdvance> merged) {
        String conversationId = batch.conversationId();
        long minBatchSeq = batch.beginSeq();
        long maxSeq = batch.endSeq();
        for (Message message : batch.messages()) {
            if (message == null || message.getChatType() == ChatType.GROUP) {
                continue;
            }
            mergeUserAdvance(merged, message.getSenderId(), conversationId, minBatchSeq, maxSeq, null);
            if (message.getReceiverId() != null && !message.getReceiverId().equals(message.getSenderId())) {
                Long unreadSeq = countsTowardUnread(message) ? message.getSeq() : null;
                mergeUserAdvance(merged, message.getReceiverId(), conversationId, minBatchSeq, maxSeq, unreadSeq);
            }
        }
    }

    private static void mergeUserAdvance(
            Map<UserConvKey, PendingUserAdvance> merged,
            String userId,
            String conversationId,
            long minBatchSeq,
            long maxSeq,
            Long unreadSeq) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        UserConvKey key = new UserConvKey(userId, conversationId);
        PendingUserAdvance pending = merged.computeIfAbsent(
                key, ignored -> new PendingUserAdvance(minBatchSeq, maxSeq));
        pending.minBatchSeq = Math.min(pending.minBatchSeq, minBatchSeq);
        pending.maxSeq = Math.max(pending.maxSeq, maxSeq);
        if (unreadSeq != null) {
            pending.unreadSeqs.add(unreadSeq);
        }
    }

    private static boolean countsTowardUnread(Message message) {
        return message != null
                && (message.getOptions() == null || !Boolean.FALSE.equals(message.getOptions().getNeedUnreadCount()));
    }
}
