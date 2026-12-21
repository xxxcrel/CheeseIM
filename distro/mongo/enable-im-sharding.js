/*
 * CheeseIM Mongo 分片与索引 migration。
 *
 * 运行方式：
 *   mongosh "mongodb://<mongos>/admin" \
 *     --eval 'var CHEESEIM_DB="cheese_im"' \
 *     distro/mongo/enable-im-sharding.js
 *
 * 约束：
 * - 只能连接 mongos；脚本拒绝在 standalone / replica-set member 上伪执行。
 * - 可重复执行；已有不兼容 shard key 或同名异构索引时立即失败。
 * - conversation 只在 conversation_delivery_preference 回填完成后分片。
 */

(function () {
    "use strict";

    var databaseName = typeof CHEESEIM_DB === "string" && CHEESEIM_DB.length > 0
        ? CHEESEIM_DB
        : "cheese_im";
    var admin = db.getSiblingDB("admin");
    var hello = admin.runCommand({hello: 1});
    if (!hello.ok || hello.msg !== "isdbgrid") {
        throw new Error("B05_NOT_MONGOS: enable-im-sharding.js must run through mongos");
    }

    var appDb = db.getSiblingDB(databaseName);
    var configDb = db.getSiblingDB("config");

    function namespace(collectionName) {
        return databaseName + "." + collectionName;
    }

    function sameKey(left, right) {
        return EJSON.stringify(left) === EJSON.stringify(right);
    }

    function currentSharding(collectionName) {
        return configDb.collections.findOne({_id: namespace(collectionName), dropped: {$ne: true}});
    }

    function preflightShardKey(collectionName, expectedKey) {
        var current = currentSharding(collectionName);
        if (current && !sameKey(current.key, expectedKey)) {
            throw new Error(
                "B05_INCOMPATIBLE_SHARD_KEY: " + namespace(collectionName)
                + " current=" + EJSON.stringify(current.key)
                + " expected=" + EJSON.stringify(expectedKey)
            );
        }
    }

    function assertCommandWorked(result, context) {
        if (!result || result.ok !== 1) {
            throw new Error(
                "B05_COMMAND_FAILED: " + context + " result=" + EJSON.stringify(result)
            );
        }
    }

    function ensureCollection(collectionName) {
        if (!appDb.getCollectionNames().includes(collectionName)) {
            assertCommandWorked(appDb.createCollection(collectionName), "createCollection:" + collectionName);
        }
    }

    function ensureIndex(collectionName, keys, options) {
        ensureCollection(collectionName);
        appDb.getCollection(collectionName).createIndex(keys, options);
    }

    function dropIndexIfExists(collectionName, indexName) {
        if (!appDb.getCollectionNames().includes(collectionName)) {
            return;
        }
        var coll = appDb.getCollection(collectionName);
        var exists = coll.getIndexes().some(function (idx) {
            return idx.name === indexName;
        });
        if (exists) {
            coll.dropIndex(indexName);
        }
    }

    function ensureSharded(collectionName, shardKey) {
        if (currentSharding(collectionName)) {
            print("B05_ALREADY_SHARDED " + namespace(collectionName));
            return;
        }
        assertCommandWorked(
            sh.shardCollection(namespace(collectionName), shardKey),
            "shardCollection:" + namespace(collectionName)
        );
        print("B05_SHARDED " + namespace(collectionName) + " " + EJSON.stringify(shardKey));
    }

    // 先完成全量 preflight，避免执行一半才发现已有环境与计划不兼容。
    preflightShardKey("message_block", {conversationId: "hashed"});
    preflightShardKey("message_id_mapping", {conversationId: "hashed"});
    preflightShardKey("message_mutation", {conversationId: "hashed"});
    preflightShardKey("conversation_sequence", {_id: "hashed"});
    preflightShardKey("user_conversation_sync_point", {userId: 1, conversationId: 1});
    preflightShardKey("device_conversation_delivery", {userId: 1, deviceId: 1, conversationId: 1});
    preflightShardKey("conversation_control_event", {cursorShard: 1, _id: 1});
    preflightShardKey("conversation_version_log", {ownerUserId: 1, versionId: 1});
    preflightShardKey("group_member", {groupId: 1, userId: 1});
    preflightShardKey("friendships", {ownerUserId: 1, friendUserId: 1});
    preflightShardKey("group_member_epoch", {groupId: 1, userId: 1});
    preflightShardKey("group_fanout_job", {_id: "hashed"});
    preflightShardKey("dlt_redrive_audit", {_id: "hashed"});
    preflightShardKey("conversation", {ownerUserId: 1, conversationId: 1});
    preflightShardKey("conversation_version_cursor", {_id: "hashed"});
    preflightShardKey(
        "conversation_delivery_preference",
        {conversationId: 1, ownerUserId: 1}
    );
    var invalidBlockedPreferences = appDb.getCollection("conversation").countDocuments({
        receiveOpt: 1,
        $or: [
            {conversationId: {$exists: false}},
            {conversationId: null},
            {ownerUserId: {$exists: false}},
            {ownerUserId: null}
        ]
    });
    if (invalidBlockedPreferences > 0) {
        throw new Error(
            "B05_INVALID_CONVERSATION_PREFERENCE_ROWS count=" + invalidBlockedPreferences
        );
    }

    assertCommandWorked(admin.runCommand({enableSharding: databaseName}), "enableSharding:" + databaseName);

    ensureIndex(
        "message_block",
        {conversationId: "hashed"},
        {name: "shard_message_block_conversation"}
    );
    ensureIndex(
        "message_block",
        {conversationId: 1, blockNo: -1},
        {name: "idx_message_block_conversation_block"}
    );

    ensureIndex(
        "message_id_mapping",
        {conversationId: "hashed"},
        {name: "shard_message_mapping_conversation"}
    );
    ensureIndex(
        "message_id_mapping",
        {serverMsgId: 1},
        {name: "idx_message_mapping_server_msg_id"}
    );
    ensureIndex(
        "conversation_version_cursor",
        {_id: "hashed"},
        {name: "shard_conversation_version_cursor_owner"}
    );
    ensureIndex(
        "conversation_control_event",
        {cursorShard: 1, _id: 1},
        {name: "shard_control_event_shard_id"}
    );
    ensureIndex(
        "conversation_version_log",
        {ownerUserId: "hashed"},
        {name: "shard_conversation_version_log_owner"}
    );
    ensureIndex(
        "message_mutation",
        {conversationId: "hashed"},
        {name: "shard_message_mutation_conversation"}
    );
    ensureIndex(
        "message_id_mapping",
        {conversationId: 1, seq: 1},
        {name: "idx_message_mapping_conversation_seq"}
    );
    ensureIndex(
        "message_id_mapping",
        {conversationId: 1, senderId: 1, clientMsgId: 1},
        {name: "idx_message_mapping_conv_sender_client"}
    );
    // message_block 无自动 TTL，移除旧版 90 天盲目 TTL 防止有效历史仍在时映射先失效。
    dropIndexIfExists("message_id_mapping", "ttl_message_mapping_created_at");

    ensureIndex(
        "group_member_epoch",
        {groupId: 1},
        {name: "shard_group_member_epoch_group"}
    );
    ensureIndex(
        "group_member_epoch",
        {groupId: 1, userId: 1, joinedVersion: 1},
        {name: "uk_group_user_joined", unique: true}
    );
    ensureIndex(
        "group_member_epoch",
        {groupId: 1, userId: 1, leftVersionExclusive: 1},
        {name: "uk_group_user_epoch_end", unique: true}
    );
    ensureIndex(
        "group_member_epoch",
        {groupId: 1, joinedVersion: 1, userId: 1, epochId: 1, leftVersionExclusive: 1},
        {name: "idx_group_snapshot_page"}
    );

    ensureIndex(
        "group_fanout_job",
        {_id: "hashed"},
        {name: "shard_group_fanout_job_id"}
    );
    ensureIndex(
        "group_fanout_job",
        {status: 1, leaseUntil: 1},
        {name: "idx_fanout_status_lease"}
    );
    ensureIndex(
        "group_fanout_job",
        {expireAt: 1},
        {name: "ttl_fanout_job_expire_at", expireAfterSeconds: 0}
    );

    ensureIndex(
        "dlt_redrive_audit",
        {_id: "hashed"},
        {name: "shard_dlt_redrive_audit_id"}
    );
    ensureIndex(
        "dlt_redrive_audit",
        {dltTopic: 1, partition: 1, dltOffset: 1, createdAt: -1},
        {name: "idx_dlt_record_created"}
    );
    ensureIndex(
        "dlt_redrive_audit",
        {status: 1, leaseUntil: 1},
        {name: "idx_dlt_status_lease"}
    );

    ensureIndex(
        "conversation_delivery_preference",
        {conversationId: 1, ownerUserId: 1},
        {name: "uk_conversation_owner_preference", unique: true}
    );
    ensureIndex(
        "conversation_delivery_preference",
        {conversationId: 1, receiveOption: 1, ownerUserId: 1},
        {name: "idx_conversation_option_owner"}
    );
    ensureIndex(
        "conversation",
        {ownerUserId: 1, conversationId: 1},
        {name: "uniq_owner_conversation", unique: true}
    );
    ensureIndex(
        "conversation",
        {ownerUserId: 1, updatedAt: -1},
        {name: "owner_updated"}
    );
    ensureIndex(
        "conversation",
        {ownerUserId: 1, pinned: -1, updatedAt: -1},
        {name: "owner_pinned_updated"}
    );
    ensureIndex(
        "conversation_sequence",
        {_id: "hashed"},
        {name: "idx_conversation_sequence_id_hashed"}
    );
    ensureIndex(
        "user_conversation_sync_point",
        {userId: 1, conversationId: 1},
        {name: "idx_user_conv", unique: true}
    );
    ensureIndex(
        "device_conversation_delivery",
        {userId: 1, deviceId: 1, conversationId: 1},
        {name: "user_device_conversation", unique: true}
    );
    ensureIndex(
        "conversation_control_event",
        {targetUserIds: 1, cursor: 1},
        {name: "target_cursor"}
    );
    ensureIndex(
        "conversation_control_event",
        {cursorShard: 1, deliveryStateCode: 1, cursor: 1, expiresAt: 1},
        {name: "pending_by_shard"}
    );
    ensureIndex(
        "conversation_control_event",
        {cursorShard: 1, deliveryStateCode: 1, claimExpiresAt: 1, cursor: 1},
        {name: "expired_claim_by_shard"}
    );
    ensureIndex(
        "conversation_control_event",
        {expiresAt: 1},
        {name: "ttl_control_event_expires_at", expireAfterSeconds: 0}
    );
    ensureIndex(
        "conversation_version_log",
        {ownerUserId: 1, version: -1},
        {name: "owner_version"}
    );
    ensureIndex(
        "conversation_version_log",
        {ownerUserId: 1, versionId: 1, version: 1},
        {name: "owner_version_id_version", unique: true}
    );
    ensureIndex(
        "conversation_version_log",
        {createdAt: 1},
        {name: "ttl_version_log_created_at", expireAfterSeconds: 2592000}
    );
    ensureIndex(
        "message_mutation",
        {conversationId: 1, createdAt: 1, _id: 1},
        {name: "conversation_created_mutation_idx"}
    );
    ensureIndex(
        "group_member",
        {groupId: 1, userId: 1},
        {name: "uk_group_member", unique: true}
    );
    ensureIndex(
        "group_member",
        {userId: 1, groupId: 1},
        {name: "idx_user_group"}
    );
    ensureIndex(
        "group_member",
        {groupId: 1, roleLevel: -1, joinTime: 1},
        {name: "idx_group_role_join"}
    );
    ensureIndex(
        "group_member",
        {userId: 1, roleLevel: -1, joinTime: 1},
        {name: "idx_user_role_join"}
    );
    ensureIndex(
        "friendships",
        {ownerUserId: 1, friendUserId: 1},
        {name: "uk_friendship_pair", unique: true}
    );
    ensureIndex(
        "friendships",
        {ownerUserId: 1, isPinned: -1, createdAt: -1},
        {name: "idx_friendship_owner_pinned_created"}
    );

    // 应用版本必须先双写该读模型；此处为存量 BLOCK(1) 偏好做幂等基线回填。
    appDb.getCollection("conversation").aggregate([
        {$match: {receiveOpt: 1}},
        {$project: {
            _id: 1,
            conversationId: 1,
            ownerUserId: 1,
            receiveOption: {$literal: 1},
            updatedAt: {$ifNull: ["$updatedAt", "$createdAt"]}
        }},
        {$merge: {
            into: "conversation_delivery_preference",
            on: ["conversationId", "ownerUserId"],
            whenMatched: "replace",
            whenNotMatched: "insert"
        }}
    ]).toArray();

    ensureSharded("message_block", {conversationId: "hashed"});
    ensureSharded("message_id_mapping", {conversationId: "hashed"});
    ensureSharded("message_mutation", {conversationId: "hashed"});
    ensureSharded("conversation_sequence", {_id: "hashed"});
    ensureSharded("user_conversation_sync_point", {userId: 1, conversationId: 1});
    ensureSharded("device_conversation_delivery", {userId: 1, deviceId: 1, conversationId: 1});
    ensureSharded("conversation_control_event", {cursorShard: 1, _id: 1});
    ensureSharded("conversation_version_log", {ownerUserId: 1, versionId: 1});
    ensureSharded("group_member", {groupId: 1, userId: 1});
    ensureSharded("friendships", {ownerUserId: 1, friendUserId: 1});
    ensureSharded("group_member_epoch", {groupId: 1, userId: 1});
    ensureSharded("group_fanout_job", {_id: "hashed"});
    ensureSharded("dlt_redrive_audit", {_id: "hashed"});
    ensureSharded("conversation_version_cursor", {_id: "hashed"});
    ensureSharded(
        "conversation_delivery_preference",
        {conversationId: 1, ownerUserId: 1}
    );
    ensureSharded("conversation", {ownerUserId: 1, conversationId: 1});

    print("B05_COMPLETE database=" + databaseName);
}());
