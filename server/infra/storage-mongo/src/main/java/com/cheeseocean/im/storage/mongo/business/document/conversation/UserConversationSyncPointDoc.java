package com.cheeseocean.im.storage.mongo.business.document.conversation;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.mapping.Document;

/**
 * 用户-会话同步位点 MongoDB 持久化文档（集合：{@code user_conversation_sync_point}），
 * 独立承载高频写入的 {@code readSeq} 与 {@code maxSeq} 水位。
 *
 * @author xxxcrel
 */
@Document("user_conversation_sync_point")
@CompoundIndexes({
        @CompoundIndex(name = "idx_user_conv", def = "{'userId': 1, 'conversationId': 1}", unique = true, collation = "simple")
})
@Data
public class UserConversationSyncPointDoc {

    @Id
    private String id;

    /** 用户 ID。 */
    private String userId;
    /** 会话唯一标识。 */
    private String conversationId;
    /** 用户已读水位线。 */
    private long readSeq;
    /** 用户当前已同步到的最大序列号。 */
    private long maxSeq;
    /** 用户历史可见下界（清空历史截止序列号）。 */
    private long minSeq;
    /** 用户主动删除会话的消息边界（单调递增）。 */
    private long deletedSeq;
}
