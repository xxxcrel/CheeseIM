package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 已读状态统一实现。
 *
 * <p>Redis 热状态提供单调水位，写后缓冲负责落 Mongo；版本日志与控制事件 outbox 使用按
 * {@code (reader, conversationId, readSeq)} 固定的幂等键，使首次推进后部分失败的相同 ACK 重试
 * 在水位不变时仍可安全补齐缺失事件而不产生重复版本或重复 outbox。在线投递失败保留
 * {@code PENDING}，由控制事件补偿调度器与客户端游标拉取恢复。</p>
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class ReadStateServiceImpl implements ReadStateService {

    private final ConversationService conversationService;
    private final ConversationStateStore conversationStateStore;
    private final ReadSeqPersistenceWriter readSeqPersistenceWriter;
    private final ReadStateAsyncEventWriter readStateAsyncEventWriter;
    private final ConversationVisibilityResolver visibilityResolver;

    @DubboReference(check = false, retries = 0)
    private MessageHistoryQueryService messageHistoryQueryService;

    @Autowired
    public ReadStateServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            ReadSeqPersistenceWriter readSeqPersistenceWriter,
            ReadStateAsyncEventWriter readStateAsyncEventWriter,
            ConversationVisibilityResolver visibilityResolver) {
        this(conversationService, conversationStateStore, readSeqPersistenceWriter,
                readStateAsyncEventWriter, visibilityResolver, null);
    }

    ReadStateServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            ReadSeqPersistenceWriter readSeqPersistenceWriter,
            ReadStateAsyncEventWriter readStateAsyncEventWriter,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService) {
        this.conversationService = conversationService;
        this.conversationStateStore = conversationStateStore;
        this.readSeqPersistenceWriter = readSeqPersistenceWriter;
        this.readStateAsyncEventWriter = readStateAsyncEventWriter;
        this.visibilityResolver = visibilityResolver;
        this.messageHistoryQueryService = messageHistoryQueryService;
    }

    @Override
    public ReadSeqUpdate acknowledge(String userId, String conversationId, long requestedReadSeq) {
        if (isBlank(userId) || isBlank(conversationId) || requestedReadSeq <= 0) {
            ImMetrics.readAdvance("invalid");
            return null;
        }
        UserConversation conversation = visibilityResolver.resolveAuthorizedConversation(
                conversationService, userId, conversationId);
        if (conversation == null) {
            ImMetrics.readAdvance("not_found");
            return null;
        }

        ConversationVisibilityResolver.VisibleConversationRange visible =
                visibilityResolver.resolveSingle(userId, conversationId, messageHistoryQueryService);
        if (!visible.authorized()) {
            ImMetrics.readAdvance("not_found");
            return null;
        }
        long knownReadSeq = visibilityResolver.resolveReadSeq(userId, conversationId);
        long knownMaxSeq = visible.publishedMaxSeq();
        ConversationStateStore.ReadState state;
        if (visible.superGroup()) {
            state = conversationStateStore.advanceReadSeqOnly(
                    userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq);
        } else {
            Integer exactUnreadAfterRead = resolveExactUnreadAfterPartialRead(
                    conversation, userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq);
            state = exactUnreadAfterRead == null
                    ? conversationStateStore.advanceReadState(
                            userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq)
                    : conversationStateStore.advanceReadState(
                            userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq, exactUnreadAfterRead);
        }
        // 重复 ACK 同样补写 Mongo，避免首次推进后进程在持久化入队前退出造成永久缺口；仅追平时清零会话未读快照。
        if (state.readSeq() > 0) {
            boolean caughtUp = state.readSeq() >= knownMaxSeq && state.unread() == 0;
            if (caughtUp) {
                readSeqPersistenceWriter.enqueue(userId, conversationId, state.readSeq());
            } else {
                readSeqPersistenceWriter.enqueue(userId, conversationId, state.readSeq(), false);
            }
        }

        // 热状态已推进但上次 version-log / outbox 失败时，相同水位重试（requestedReadSeq >= readSeq）
        // 仍须按确定性幂等键补齐缺失事件；更旧的乱序 ACK 不补发老水位事件。
        boolean shouldCompleteEvents = state.changed()
                || (state.readSeq() > 0 && requestedReadSeq >= state.readSeq());
        if (!shouldCompleteEvents) {
            ImMetrics.readAdvance("unchanged");
            return result(userId, conversationId, state.readSeq(), false, List.of());
        }

        List<String> targets = notificationTargets(conversation, userId);
        if (readStateAsyncEventWriter != null) {
            String readEventId = ReadStateAsyncEventWriter.buildReadEventId(userId, conversationId, state.readSeq());
            readStateAsyncEventWriter.enqueue(userId, conversationId, state.readSeq(), readEventId, targets);
        }

        if (!state.changed()) {
            ImMetrics.readAdvance("unchanged");
            return result(userId, conversationId, state.readSeq(), false, List.of());
        }
        ImMetrics.readAdvance("advanced");
        return result(userId, conversationId, state.readSeq(), true, targets);
    }

    private Integer resolveExactUnreadAfterPartialRead(
            UserConversation conversation,
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownReadSeq,
            long knownMaxSeq) {
        // 活跃群聊成员频繁上报部分已读，跳过同步扫描历史块，交由 maxSeq - readSeq 估算与按需快照回算，防止打穿 postmaster/DB。
        if (conversation != null && conversation.getChatType() == ChatType.GROUP.getCode()) {
            return null;
        }
        long clampedTarget = Math.min(requestedReadSeq, knownMaxSeq);
        if (clampedTarget <= knownReadSeq || clampedTarget >= knownMaxSeq || messageHistoryQueryService == null) {
            return null;
        }
        try {
            long remaining = messageHistoryQueryService.countUnreadMessages(
                    conversationId, userId, clampedTarget, knownMaxSeq);
            return remaining >= 0L ? (int) Math.min(Integer.MAX_VALUE, remaining) : null;
        } catch (RuntimeException ignored) {
            // 历史查询短时不可用不阻塞已读推进；存储层会失效未读缓存，待下次快照按历史精确回算。
            return null;
        }
    }

    private List<String> notificationTargets(UserConversation conversation, String readerUserId) {
        List<String> targets = new ArrayList<>();
        targets.add(readerUserId);
        if (conversation.getChatType() == ChatType.PRIVATE.getCode()
                && !isBlank(conversation.getTargetId())
                && !readerUserId.equals(conversation.getTargetId())) {
            targets.add(conversation.getTargetId());
        }
        return targets;
    }

    private ReadSeqUpdate result(
            String userId, String conversationId, long readSeq, boolean changed,
            List<String> notificationTargets) {
        ReadSeqUpdate result = new ReadSeqUpdate();
        result.setConversationId(conversationId);
        result.setReaderUserId(userId);
        result.setReadSeq(readSeq);
        result.setChanged(changed);
        result.setNotifyUserIds(notificationTargets);
        return result;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
