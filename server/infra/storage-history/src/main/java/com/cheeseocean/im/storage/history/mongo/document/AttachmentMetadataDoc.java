package com.cheeseocean.im.storage.history.mongo.document;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * attachmentId 到消息的 Mongo 点查索引。
 *
 * @author xxxcrel
 */
@Data
@Document("attachment_metadata")
public class AttachmentMetadataDoc {

    @Id
    private String id;
    private String conversationId;
    private String serverMsgId;
    private String clientMsgId;
    private Long seq;
    private String senderId;
    private Integer contentType;
    private Long sendTime;
    private Instant createdAt;
}
