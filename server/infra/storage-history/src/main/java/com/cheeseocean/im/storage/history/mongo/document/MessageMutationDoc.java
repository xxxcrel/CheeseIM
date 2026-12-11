package com.cheeseocean.im.storage.history.mongo.document;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * 消息撤回/编辑 overlay Mongo 文档；不得物理修改 message_block。
 *
 * @author xxxcrel
 */
@Data
@Document("message_mutation")
@CompoundIndexes({
        @CompoundIndex(name = "conversation_created_mutation_idx",
                def = "{'conversationId': 1, 'createdAt': 1, '_id': 1}")
})
public class MessageMutationDoc {

    @Id
    private String id;
    private String serverMsgId;
    private String conversationId;
    private Integer mutationType;
    private String operatorUserId;
    private String operatorName;
    private String targetSenderId;
    private String targetSenderName;
    private String reason;
    private Long mutationVersion;
    private Instant createdAt;
}
