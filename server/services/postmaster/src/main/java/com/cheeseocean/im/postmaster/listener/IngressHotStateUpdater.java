package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code INGRESS} 历史提交成功后的热状态推进协作者。
 *
 * <p>仅按会话 O(1) 推进全会话（含带成员版本的群会话）热发布进度 {@code conv:pubState} 与 {@code conv:maxSeq}，
 * 严格在历史落盘与会话视图维护之后执行。</p>
 *
 * @author xxxcrel
 */
@Component
@RequiredArgsConstructor
class IngressHotStateUpdater {

    private final ConversationStateStore conversationStateStore;

    record ConversationMessageBatch(
            String conversationId,
            long beginSeq,
            long endSeq,
            List<Message> messages) {
    }

    /**
     * 按会话 O(1) 推进会话已发布热进度。
     */
    void advanceHotState(List<ConversationMessageBatch> batches, boolean batchMode) {
        if (conversationStateStore == null || batches == null || batches.isEmpty()) {
            return;
        }
        Map<String, ConversationStateStore.PublishedProgress> convPublished = new LinkedHashMap<>();
        boolean hasVersionedGroupPublish = false;

        for (ConversationMessageBatch batch : batches) {
            if (batch == null || batch.messages() == null || batch.messages().isEmpty()) {
                continue;
            }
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

        flushConversationPublished(convPublished, hasVersionedGroupPublish);
    }

    private void flushConversationPublished(
            Map<String, ConversationStateStore.PublishedProgress> convPublished,
            boolean hasVersionedGroupPublish) {
        if (convPublished.isEmpty()) {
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
}
