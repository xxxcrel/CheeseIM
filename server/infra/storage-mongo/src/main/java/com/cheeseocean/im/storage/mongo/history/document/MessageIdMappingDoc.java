package com.cheeseocean.im.storage.mongo.history.document;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * client/server message id Mongo 反查索引。
 *
 * @author xxxcrel
 */
@Data
@Document("message_id_mapping")
@CompoundIndexes({
        @CompoundIndex(name = "idx_message_mapping_conversation_seq", def = "{'conversationId': 1, 'seq': 1}"),
        @CompoundIndex(
                name = "idx_message_mapping_conv_sender_client",
                def = "{'conversationId': 1, 'senderId': 1, 'clientMsgId': 1}")
})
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
    /** 首次受理规范业务载荷指纹，用于重放一致性校验。 */
    private String payloadFingerprint;
    /** 映射创建时间；不设盲目 90 天自动 TTL，避免历史块未过期前提前失效。 */
    private Instant createdAt;
}
