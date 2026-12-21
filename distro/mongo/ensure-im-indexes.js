// 幂等创建 CheeseIM 全量生产索引（兼容副本集与分片集群，不依赖 auto-index-creation）。
// 用法：mongosh "$MONGODB_URI" --file distro/mongo/ensure-im-indexes.js
(function () {
    const databaseName = (typeof CHEESEIM_DB === "string" && CHEESEIM_DB.trim())
        ? CHEESEIM_DB.trim()
        : db.getName();
    const appDb = db.getSiblingDB(databaseName);

    function ensureIndex(collectionName, keySpec, options) {
        const result = appDb.getCollection(collectionName).createIndex(keySpec, options || {});
        print("INDEX_OK collection=" + collectionName + " name=" + result);
    }

    function dropIndexIfExists(collectionName, indexName) {
        if (!appDb.getCollectionNames().includes(collectionName)) {
            return;
        }
        const coll = appDb.getCollection(collectionName);
        const exists = coll.getIndexes().some((idx) => idx.name === indexName);
        if (exists) {
            coll.dropIndex(indexName);
            print("INDEX_DROPPED collection=" + collectionName + " name=" + indexName);
        }
    }

    // 历史与消息变更
    ensureIndex("message_block", {conversationId: 1, blockNo: -1}, {name: "idx_message_block_conversation_block"});
    ensureIndex("message_id_mapping", {conversationId: "hashed"}, {name: "shard_message_mapping_conversation"});
    ensureIndex("message_id_mapping", {serverMsgId: 1}, {name: "idx_message_mapping_server_msg_id"});
    ensureIndex("message_id_mapping", {conversationId: 1, seq: 1}, {name: "idx_message_mapping_conversation_seq"});
    ensureIndex("message_id_mapping", {conversationId: 1, senderId: 1, clientMsgId: 1}, {name: "idx_message_mapping_conv_sender_client"});
    // message_block 无自动 TTL，移除旧版 90 天盲目 TTL 防止有效历史仍在时映射先失效。
    dropIndexIfExists("message_id_mapping", "ttl_message_mapping_created_at");
    ensureIndex("message_mutation", {conversationId: "hashed"}, {name: "shard_message_mutation_conversation"});
    ensureIndex("message_mutation", {conversationId: 1, createdAt: 1, _id: 1}, {name: "conversation_created_mutation_idx"});

    // 会话、同步水位与控制事件
    ensureIndex("conversation", {ownerUserId: 1, conversationId: 1}, {name: "uniq_owner_conversation", unique: true});
    ensureIndex("conversation", {ownerUserId: 1, updatedAt: -1}, {name: "owner_updated"});
    ensureIndex("conversation", {ownerUserId: 1, pinned: -1, updatedAt: -1}, {name: "owner_pinned_updated"});
    ensureIndex("conversation", {conversationId: 1, ownerUserId: 1}, {name: "idx_conversation_owner"});
    ensureIndex("conversation_delivery_preference", {conversationId: 1, ownerUserId: 1}, {name: "uk_conversation_owner_preference", unique: true});
    ensureIndex("conversation_delivery_preference", {conversationId: 1, receiveOption: 1, ownerUserId: 1}, {name: "idx_conversation_option_owner"});
    ensureIndex("user_conversation_sync_point", {userId: 1, conversationId: 1}, {name: "idx_user_conv", unique: true});
    ensureIndex("device_conversation_delivery", {userId: 1, deviceId: 1, conversationId: 1}, {name: "user_device_conversation", unique: true});
    ensureIndex("conversation_control_event", {cursorShard: 1, _id: 1}, {name: "shard_control_event_shard_id"});
    ensureIndex("conversation_control_event", {targetUserIds: 1, cursor: 1}, {name: "target_cursor"});
    ensureIndex("conversation_control_event", {cursorShard: 1, deliveryStateCode: 1, cursor: 1, expiresAt: 1}, {name: "pending_by_shard"});
    ensureIndex("conversation_control_event", {cursorShard: 1, deliveryStateCode: 1, claimExpiresAt: 1, cursor: 1, expiresAt: 1}, {name: "expired_claim_by_shard"});
    ensureIndex("conversation_control_event", {expiresAt: 1}, {name: "ttl_control_event_expires_at", expireAfterSeconds: 0});
    ensureIndex("conversation_version_log", {ownerUserId: 1, version: -1}, {name: "owner_version"});
    ensureIndex("conversation_version_log", {ownerUserId: 1, versionId: 1, version: 1}, {name: "owner_version_id_version", unique: true});
    ensureIndex("conversation_version_log", {ownerUserId: 1, idempotencyKey: 1}, {
        name: "owner_idempotency_key",
        unique: true,
        partialFilterExpression: {idempotencyKey: {$exists: true}}
    });
    ensureIndex("conversation_version_log", {createdAt: 1}, {name: "ttl_version_log_created_at", expireAfterSeconds: 2592000});

    // 群组与异步扇出
    ensureIndex("group_member", {groupId: 1, userId: 1}, {name: "uk_group_member", unique: true});
    ensureIndex("group_member", {userId: 1, groupId: 1}, {name: "idx_user_group"});
    ensureIndex("group_member", {groupId: 1, roleLevel: -1, joinTime: 1}, {name: "idx_group_role_join"});
    ensureIndex("group_member", {userId: 1, roleLevel: -1, joinTime: 1}, {name: "idx_user_role_join"});
    ensureIndex("group_member", {groupId: 1, joinTime: 1, userId: 1}, {name: "idx_group_join_user"});
    ensureIndex("group_member_epoch", {groupId: 1, userId: 1, joinedVersion: 1}, {name: "uk_group_user_joined", unique: true});
    ensureIndex("group_member_epoch", {groupId: 1, userId: 1, leftVersionExclusive: 1}, {name: "uk_group_user_epoch_end", unique: true});
    ensureIndex("group_member_epoch", {groupId: 1, joinedVersion: 1, userId: 1, epochId: 1, leftVersionExclusive: 1}, {name: "idx_group_snapshot_page"});
    ensureIndex("group_fanout_job", {status: 1, leaseUntil: 1}, {name: "idx_fanout_status_lease"});
    ensureIndex("group_fanout_job", {expireAt: 1}, {name: "ttl_fanout_job_expire_at", expireAfterSeconds: 0});
    ensureIndex("group_request", {userId: 1, groupId: 1}, {name: "uk_group_request", unique: true});
    ensureIndex("group_request", {groupId: 1, handleResult: 1, reqTime: -1}, {name: "idx_group_pending"});

    // 用户、群组、社交关系与 DLT 审计（与 @Document("user") / @Document("group") 集合名严格一致）
    ensureIndex("user", {appManagerLevel: 1, createTime: -1}, {name: "idx_user_level_create"});
    ensureIndex("group", {status: 1, createTime: -1}, {name: "idx_group_status_create"});
    ensureIndex("friendships", {ownerUserId: 1, friendUserId: 1}, {name: "uk_friendship_pair", unique: true});
    ensureIndex("friendships", {ownerUserId: 1, isPinned: -1, createdAt: -1}, {name: "idx_friendship_owner_pinned_created"});
    ensureIndex("friendships", {friendUserId: 1}, {name: "idx_friendship_friend"});
    ensureIndex("friend_requests", {fromUserId: 1, toUserId: 1}, {name: "uk_friend_request_pair", unique: true});
    ensureIndex("friend_requests", {toUserId: 1, handleResult: 1, updatedAt: -1}, {name: "idx_friend_request_incoming"});
    ensureIndex("friend_requests", {fromUserId: 1, handleResult: 1, updatedAt: -1}, {name: "idx_friend_request_outgoing"});
    ensureIndex("blacklist", {ownerUserId: 1, blockUserId: 1}, {name: "uk_blacklist_pair", unique: true});
    ensureIndex("dlt_redrive_audit", {dltTopic: 1, partition: 1, dltOffset: 1, createdAt: -1}, {name: "idx_dlt_record_created"});
    ensureIndex("dlt_redrive_audit", {status: 1, leaseUntil: 1}, {name: "idx_dlt_status_lease"});

    print("ENSURE_INDEXES_COMPLETE database=" + databaseName);
}());
