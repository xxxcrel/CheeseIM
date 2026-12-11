package com.cheeseocean.im.storage.business.mongo.document.conversation;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * 用户会话版本的原子分配游标，不参与 TTL 清理。
 *
 * @author xxxcrel
 */
@Data
@Document("conversation_version_cursor")
public class ConversationVersionCursorDoc {

    @Id
    private String ownerUserId;
    private String versionId;
    private Long version;
    private Instant updatedAt;
}
