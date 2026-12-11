package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.dto.message.HistoryMessage;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.MessagePreviewType;
import com.cheeseocean.im.common.api.enums.MessageSource;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.permission.ConversationPermissionRequest;
import com.cheeseocean.im.common.api.permission.ConversationPermissionService;
import com.cheeseocean.im.common.api.permission.PermissionCheckResult;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageBlock;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.util.BlockIndexUtil;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * 历史消息查询服务，归口于 {@code postmaster} 与历史块写入同源。
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class HistoryQueryService implements MessageHistoryQueryService {

    private static final int DEFAULT_HISTORY_LIMIT = 50;
    private static final int MAX_HISTORY_LIMIT = 200;
    private static final int MAX_RECENT_BLOCK_WINDOWS = 16;
    static final int DEFAULT_PULL_LIMIT = 100;
    static final int MAX_PULL_LIMIT = 200;
    static final int MAX_GAP_REPAIR_BLOCKS = 16;

    private final MessageHistoryRepository messageHistoryRepository;
    private final MessagePreviewResolver messagePreviewResolver;

    @DubboReference(check = false)
    private ConversationPermissionService conversationPermissionService;

    public HistoryQueryService(
            MessageHistoryRepository messageHistoryRepository,
            MessagePreviewResolver messagePreviewResolver) {
        this.messageHistoryRepository = messageHistoryRepository;
        this.messagePreviewResolver = messagePreviewResolver;
    }

    /**
     * 读取最近一页历史消息。
     */
    @Override
    public List<HistoryMessage> getConversationMessages(SessionPrincipal session, String conversationId, int limit) {
        if (!allow(session, conversationId)) {
            return new ArrayList<>();
        }
        int effectiveLimit = effectiveHistoryLimit(limit);
        List<MessageBlock> blocks = findRecentBlocks(conversationId, effectiveLimit);

        List<MessageSlot> slots = new ArrayList<>();
        for (MessageBlock block : blocks) {
            if (block == null || block.getMessages() == null) {
                continue;
            }
            for (MessageSlot slot : block.getMessages()) {
                if (slot != null) {
                    slots.add(slot);
                }
            }
        }
        slots.sort(Comparator.comparing(MessageSlot::getSeq, Comparator.nullsLast(Long::compareTo)).reversed());
        Map<String, MessageMutation> mutations = findRevokedMutations(
                slots.stream().map(MessageSlot::getServerMsgId).toList());

        List<HistoryMessage> responses = new ArrayList<>();
        for (MessageSlot slot : slots) {
            responses.add(toHistoryMessage(slot, session.getUserId(), mutations.get(slot.getServerMsgId())));
            if (responses.size() >= effectiveLimit) {
                break;
            }
        }
        return responses;
    }

    /**
     * 按 seq 区间读取消息，用于断线重连和 gap repair（调用方必须独立授权）。
     */
    @Override
    public List<Message> pullMessagesBySeqRange(String conversationId, long beginSeq, long endSeq, int limit) {
        return pullMessagesPageBySeqRange(conversationId, beginSeq, endSeq, limit).getMessages();
    }

    @Override
    public SeqRangePage pullMessagesPageBySeqRange(String conversationId, long beginSeq, long endSeq, int limit) {
        SeqRangePage page = new SeqRangePage();
        if (conversationId == null || conversationId.isBlank()
                || beginSeq <= 0L || endSeq <= 0L || endSeq < beginSeq) {
            long covered = Math.max(0L, beginSeq - 1L);
            page.setCoveredEndSeq(covered);
            page.setNextBeginSeq(Math.max(1L, beginSeq));
            page.setCompleted(true);
            return page;
        }

        int effectiveLimit = effectivePullLimit(limit);
        int perProbeBlocks = Math.min(
                MAX_GAP_REPAIR_BLOCKS,
                Math.max(2, (int) Math.ceil((double) effectiveLimit / BlockIndexUtil.BLOCK_SIZE) + 1));

        List<Message> messages = new ArrayList<>();
        long cursorSeq = beginSeq;
        long coveredEndSeq = beginSeq - 1L;
        int scannedBlocks = 0;
        boolean completed = false;
        boolean limitHit = false;

        while (scannedBlocks < MAX_GAP_REPAIR_BLOCKS && cursorSeq <= endSeq) {
            int remainingBudget = MAX_GAP_REPAIR_BLOCKS - scannedBlocks;
            int batchBudget = Math.min(perProbeBlocks, remainingBudget);
            MessageHistoryRepository.BlockRangeSlice slice =
                    messageHistoryRepository.findBlocksSliceBySeqRange(conversationId, cursorSeq, endSeq, batchBudget);
            List<MessageBlock> blocks = slice == null || slice.blocks() == null ? List.of() : slice.blocks();
            if (blocks.isEmpty()) {
                coveredEndSeq = endSeq;
                completed = true;
                break;
            }
            for (MessageBlock block : blocks) {
                if (block == null) {
                    continue;
                }
                scannedBlocks++;
                List<MessageSlot> slots = block.getMessages();
                if (slots != null) {
                    for (MessageSlot slot : slots) {
                        if (slot == null || slot.getSeq() == null) {
                            continue;
                        }
                        long seq = slot.getSeq();
                        if (seq < cursorSeq || seq > endSeq) {
                            continue;
                        }
                        if (messages.size() >= effectiveLimit) {
                            limitHit = true;
                            coveredEndSeq = messages.get(messages.size() - 1).getSeq();
                            break;
                        }
                        messages.add(toMessage(slot));
                    }
                }
                if (limitHit) {
                    break;
                }
                long blockEndSeq = resolveBlockEndSeq(block, cursorSeq);
                coveredEndSeq = Math.max(coveredEndSeq, Math.min(endSeq, blockEndSeq));
                cursorSeq = coveredEndSeq + 1L;
                if (coveredEndSeq >= endSeq) {
                    completed = true;
                    break;
                }
                if (messages.size() >= effectiveLimit) {
                    limitHit = true;
                    break;
                }
            }
            if (limitHit || completed) {
                break;
            }
            if (!slice.hasMoreBlocks()) {
                coveredEndSeq = endSeq;
                completed = true;
                break;
            }
        }

        if (!completed && coveredEndSeq >= endSeq) {
            completed = true;
        }
        applyMutations(messages);
        page.setMessages(messages);
        page.setCoveredEndSeq(coveredEndSeq);
        page.setNextBeginSeq(coveredEndSeq + 1L);
        page.setCompleted(completed);
        page.setScannedBlocks(scannedBlocks);
        return page;
    }

    @Override
    public long countUnreadMessages(String conversationId, String readerUserId, long afterSeq, long upToSeq) {
        if (conversationId == null || conversationId.isBlank()
                || readerUserId == null || readerUserId.isBlank()
                || upToSeq <= afterSeq) {
            return 0L;
        }
        return Math.max(0L, messageHistoryRepository.countUnreadMessages(
                conversationId, readerUserId, afterSeq, upToSeq));
    }

    private List<MessageBlock> findRecentBlocks(String conversationId, int limit) {
        if (conversationId == null || conversationId.isBlank()) {
            return new ArrayList<>();
        }
        return messageHistoryRepository.findRecentBlocks(conversationId, limit, MAX_RECENT_BLOCK_WINDOWS);
    }

    private int effectiveHistoryLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_HISTORY_LIMIT;
        }
        return Math.min(limit, MAX_HISTORY_LIMIT);
    }

    private int effectivePullLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_PULL_LIMIT;
        }
        return Math.min(limit, MAX_PULL_LIMIT);
    }

    private long resolveBlockEndSeq(MessageBlock block, long fallbackSeq) {
        if (block.getEndSeq() != null && block.getEndSeq() > 0L) {
            return block.getEndSeq();
        }
        if (block.getBlockNo() != null && block.getBlockNo() >= 0L) {
            return (block.getBlockNo() + 1L) * BlockIndexUtil.BLOCK_SIZE;
        }
        long maxSlotSeq = fallbackSeq;
        if (block.getMessages() != null) {
            for (MessageSlot slot : block.getMessages()) {
                if (slot != null && slot.getSeq() != null && slot.getSeq() > maxSlotSeq) {
                    maxSlotSeq = slot.getSeq();
                }
            }
        }
        return maxSlotSeq;
    }

    private HistoryMessage toHistoryMessage(
            MessageSlot slot,
            String viewerUserId,
            MessageMutation mutation) {
        MessagePreviewResolver.Preview preview = messagePreviewResolver.resolve(slot, viewerUserId);
        HistoryMessage response = new HistoryMessage();
        response.setSequence(slot.getSeq());
        response.setServerMsgId(slot.getServerMsgId());
        response.setSenderId(slot.getSenderId());
        response.setSenderName(slot.getSenderName() == null ? slot.getSenderId() : slot.getSenderName());
        response.setContent(preview.text());
        response.setPreviewType(preview.type());
        response.setSendTime(slot.getSendTime());
        if (mutation != null) {
            response.setRevoked(true);
            response.setContent("消息已撤回");
            response.setPreviewType(MessagePreviewType.REVOKE);
            response.setRevokeOperatorUserId(mutation.getOperatorUserId());
            response.setRevokeOperatorName(mutation.getOperatorName());
            response.setRevokedAt(mutation.getCreatedAt() == null ? null : mutation.getCreatedAt().toEpochMilli());
            response.setMutationVersion(mutation.getMutationVersion());
        }
        return response;
    }

    private void applyMutations(List<Message> messages) {
        Map<String, MessageMutation> mutations = findRevokedMutations(
                messages.stream().map(Message::getServerMsgId).toList());
        for (Message message : messages) {
            MessageMutation mutation = mutations.get(message.getServerMsgId());
            if (mutation == null) {
                continue;
            }
            message.setStatus(MessageStatus.REVOKED);
            message.setContent(null);
            Map<String, String> attributes = message.getAttributes() == null
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(message.getAttributes());
            attributes.put("mutationType", "REVOKED");
            attributes.put("mutationVersion", String.valueOf(mutation.getMutationVersion()));
            attributes.put("revokedAt", String.valueOf(mutation.getCreatedAt()));
            attributes.put("operatorUserId", Objects.toString(mutation.getOperatorUserId(), ""));
            message.setAttributes(attributes);
        }
    }

    private Map<String, MessageMutation> findRevokedMutations(List<String> serverMsgIds) {
        Set<String> ids = new HashSet<>();
        for (String serverMsgId : serverMsgIds) {
            if (serverMsgId != null && !serverMsgId.isBlank()) {
                ids.add(serverMsgId + ":REVOKED");
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<MessageMutation> mutations = messageHistoryRepository.findRevokedMutations(serverMsgIds);
        Map<String, MessageMutation> byServerMsgId = new HashMap<>();
        for (MessageMutation mutation : mutations) {
            if (mutation != null && mutation.getServerMsgId() != null) {
                byServerMsgId.put(mutation.getServerMsgId(), mutation);
            }
        }
        return byServerMsgId;
    }

    private Message toMessage(MessageSlot slot) {
        Message message = new Message();
        message.setSeq(slot.getSeq());
        message.setClientMsgId(slot.getClientMsgId());
        message.setServerMsgId(slot.getServerMsgId());
        message.setSenderId(slot.getSenderId());
        message.setSenderNickName(slot.getSenderName());
        message.setReceiverId(firstNonBlank(slot.getReceiverId(), slot.getRecvId()));
        message.setGroupId(slot.getGroupId());
        message.setChatType(fromCode(slot.getSessionType(), ChatType::fromCode));
        message.setContentType(fromCode(slot.getContentType(), ContentType::fromCode));
        message.setContent(toBytes(slot.getContent()));
        message.setSendTime(slot.getSendTime());
        message.setCreateTime(slot.getCreateTime());
        message.setStatus(fromCode(slot.getStatus(), MessageStatus::fromCode));
        message.setPlatformType(PlatformType.fromCode(slot.getPlatformType()));
        message.setUniqueId(slot.getUniqueId());
        message.setSource(fromCode(slot.getSource(), MessageSource::fromCode));
        message.setOptions(slot.getOptions());
        message.setAttributes(slot.getAttributes() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(slot.getAttributes()));
        return message;
    }

    private byte[] toBytes(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof byte[] bytes) {
            return bytes;
        }
        if (value instanceof String text) {
            return text.getBytes(StandardCharsets.UTF_8);
        }
        return null;
    }

    private String firstNonBlank(String primary, String secondary) {
        if (primary != null && !primary.isBlank()) {
            return primary;
        }
        return secondary;
    }

    private <T> T fromCode(Integer code, IntFunction<T> mapper) {
        if (code == null) {
            return null;
        }
        try {
            return mapper.apply(code);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private boolean allow(SessionPrincipal session, String conversationId) {
        if (session == null || session.getUserId() == null || session.getUserId().isBlank()
                || conversationId == null || conversationId.isBlank()) {
            return false;
        }
        if (conversationPermissionService == null) {
            return false;
        }
        ConversationPermissionRequest request = new ConversationPermissionRequest();
        request.setTenantId(session.getTenantId());
        request.setUserId(session.getUserId());
        request.setConversationId(conversationId);
        try {
            PermissionCheckResult result = conversationPermissionService.check(request);
            return result != null && result.isAllowed();
        } catch (RuntimeException ignored) {
            // 退出群后 provider 故障不能复用过去的 allow；授权不可用即拒绝读取。
            return false;
        }
    }
}
