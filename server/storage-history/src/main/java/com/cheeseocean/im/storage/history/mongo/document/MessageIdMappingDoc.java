package com.cheeseocean.im.storage.history.mongo.document;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/** client/server message id Mongo 反查索引。 */
@Data
@Document("message_id_mapping")
@CompoundIndex(name = "idx_message_mapping_conversation_seq", def = "{'conversationId': 1, 'seq': 1}")
public class MessageIdMappingDoc {

    @Id
    private String id;
    private String conversationId;
    private String clientMsgId;
    @Indexed
    private String serverMsgId;
    private Long seq;
    private String senderId;
    private Long sendTime;
    private Instant createdAt;
}
