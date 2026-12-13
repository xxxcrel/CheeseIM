package com.cheeseocean.im.storage.mongo.business.document.conversation;

import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * 用户会话元数据版本日志 MongoDB 文档。
 *
 * @author xxxcrel
 */
@Document("conversation_version_log")
@CompoundIndexes({
        @CompoundIndex(name = "owner_version", def = "{'ownerUserId': 1, 'version': -1}"),
        @CompoundIndex(name = "owner_version_id_version", def = "{'ownerUserId': 1, 'versionId': 1, 'version': 1}", unique = true),
        @CompoundIndex(name = "owner_idempotency_key", def = "{'ownerUserId': 1, 'idempotencyKey': 1}",
                unique = true, partialFilter = "{'idempotencyKey': {'$exists': true}}")
})
@Data
public class ConversationVersionLogDoc {

    /** 版本日志只服务增量同步窗口（30 天），超期客户端回退全量快照同步。 */
    public static final int VERSION_LOG_TTL_SECONDS = 30 * 24 * 60 * 60;
    public static final String VERSION_LOG_TTL_EXPRESSION = "30d";

    @Id
    private String id;

    private String ownerUserId;
    private String versionId;
    private long version;
    private String conversationId;
    private ConversationVersionOperation operation;
    /** 可选幂等键（如已读补齐事件），为空时不参与唯一约束。 */
    private String idempotencyKey;

    @Indexed(name = "idx_conversation_version_log_created_at_ttl",
            expireAfter = VERSION_LOG_TTL_EXPRESSION)
    private Instant createdAt;
}
