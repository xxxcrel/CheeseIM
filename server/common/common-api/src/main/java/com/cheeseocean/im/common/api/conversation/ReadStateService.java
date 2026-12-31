package com.cheeseocean.im.common.api.conversation;

import com.cheeseocean.im.common.api.dto.conversation.ReadAckCommand;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;

import java.util.ArrayList;
import java.util.List;

/**
 * 会话已读状态服务。
 *
 * <p>所有客户端入口均通过此接口推进 readSeq，保证成员校验、上界截断、单调写入和
 * 会话版本日志只实现一次。
 *
 * @author xxxcrel
 */
public interface ReadStateService {

    /**
     * 确认用户在会话中的已读高水位。
     *
     * @return 无效用户、会话或非正位点时返回 {@code null}；其余情况返回实际状态结果
     */
    ReadSeqUpdate acknowledge(String userId, String conversationId, long readSeq);

    /**
     * 批量确认用户在会话中的已读高水位，按入参位置一一对应返回结果列表；
     * 无效、缺失或被拒绝的条目在对应位置返回 {@code null}。
     */
    default List<ReadSeqUpdate> acknowledgeBatch(List<ReadAckCommand> commands) {
        if (commands == null || commands.isEmpty()) {
            return List.of();
        }
        List<ReadSeqUpdate> results = new ArrayList<>(commands.size());
        for (ReadAckCommand command : commands) {
            if (command == null) {
                results.add(null);
            } else {
                results.add(acknowledge(
                        command.getUserId(),
                        command.getConversationId(),
                        command.getReadSeq()));
            }
        }
        return results;
    }
}
