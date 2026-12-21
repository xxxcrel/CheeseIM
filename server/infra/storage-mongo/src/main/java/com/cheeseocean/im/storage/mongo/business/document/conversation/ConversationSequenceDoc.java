package com.cheeseocean.im.storage.mongo.business.document.conversation;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

/**
 * 会话级别最大最小序列号 MongoDB 持久化文档。集合：{@code conversation_sequence}。
 *
 * <p>主键："{conversationId}"
 * 文档极简，只保存两个序列水位
 * <ul>
 *   <li>maxSeq — 服务端已分配最大消息 seq</li>
 *   <li>minSeq — 历史可见下界</li>
 * </ul>
 *
 * @author xxxcrel
 */
@Document("conversation_sequence")
@Data
public class ConversationSequenceDoc {

    /**
     * _id = "{conversationId}"
     */
    @Id
    private String id;

    /** 会话唯一标识。 */
    private String conversationId;
    /** 当前会话已分配的最大消息序列号。 */
    private long maxSeq;
    /** 当前会话历史消息仍可见的最小序列号。 */
    private long minSeq;
    /** 事务内写锁版本号，用于触发同会话并发提交时的写冲突检测。 */
    private long lockVersion;
}
