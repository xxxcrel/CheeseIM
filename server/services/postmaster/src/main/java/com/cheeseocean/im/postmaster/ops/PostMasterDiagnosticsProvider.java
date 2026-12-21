package com.cheeseocean.im.postmaster.ops;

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
 * {@code postmaster} 只读会话已提交序列与消息映射诊断提供者（仅返回序列号与撤回态，不返回消息正文）。
 *
 * @author xxxcrel
 */
@Component
public class PostMasterDiagnosticsProvider implements OpsDiagnosticsProvider {

    private final MessageHistoryRepository historyRepository;

    public PostMasterDiagnosticsProvider(
            ObjectProvider<MessageHistoryRepository> historyRepositoryProvider) {
        this.historyRepository = historyRepositoryProvider == null
                ? null : historyRepositoryProvider.getIfAvailable();
    }

    @Override
    public Map<String, Object> diagnoseConversation(String conversationId) {
        if (historyRepository == null || conversationId == null || conversationId.isBlank()) {
            return Map.of();
        }
        long minSeq = Math.max(0L, historyRepository.findMinSeq(conversationId));
        long maxSeq = Math.max(0L, historyRepository.findCommittedMaxSeq(conversationId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("primaryMinSeq", minSeq);
        out.put("primaryMaxSeq", maxSeq);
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
