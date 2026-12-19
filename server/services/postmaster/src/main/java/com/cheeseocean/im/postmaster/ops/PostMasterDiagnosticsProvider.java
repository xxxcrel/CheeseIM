package com.cheeseocean.im.postmaster.ops;

import com.cheeseocean.im.common.api.business.domain.ConversationSequence;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.ops.OpsDiagnosticsProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code postmaster} 只读会话与消息映射诊断提供者（仅返回序列号与撤回态，不返回消息正文）。
 *
 * @author xxxcrel
 */
@Component
public class PostMasterDiagnosticsProvider implements OpsDiagnosticsProvider {

    private final ConversationSequenceRepository sequenceRepository;
    private final MessageHistoryRepository historyRepository;

    public PostMasterDiagnosticsProvider(
            ObjectProvider<ConversationSequenceRepository> sequenceRepositoryProvider,
            ObjectProvider<MessageHistoryRepository> historyRepositoryProvider) {
        this.sequenceRepository = sequenceRepositoryProvider.getIfAvailable();
        this.historyRepository = historyRepositoryProvider.getIfAvailable();
    }

    @Override
    public Map<String, Object> diagnoseConversation(String conversationId) {
        if (sequenceRepository == null) {
            return Map.of();
        }
        ConversationSequence seq = sequenceRepository.find(conversationId);
        if (seq == null) {
            return Map.of("primaryMaxSeq", 0L);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("primaryMinSeq", seq.getMinSeq());
        out.put("primaryMaxSeq", seq.getMaxSeq());
        return out;
    }

    @Override
    public Map<String, Object> diagnoseMessage(String msgId) {
        if (historyRepository == null) {
            return Map.of();
        }
        MessageIdMapping mapping = historyRepository.findMappingByServerMessageId(msgId);
        if (mapping == null) {
            return Map.of("historyMappingExists", false);
        }
        List<MessageMutation> revoked = historyRepository.findRevokedMutations(List.of(msgId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("historyMappingExists", true);
        out.put("conversationId", mapping.getConversationId());
        out.put("seq", mapping.getSeq());
        out.put("clientMsgId", mapping.getClientMsgId());
        out.put("senderId", mapping.getSenderId());
        out.put("revoked", revoked != null && !revoked.isEmpty());
        return out;
    }
}
