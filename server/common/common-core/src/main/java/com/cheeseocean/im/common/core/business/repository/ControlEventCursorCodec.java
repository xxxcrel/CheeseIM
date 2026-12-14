package com.cheeseocean.im.common.core.business.repository;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 会话控制事件游标分片编码与目标用户分片切分规则，供 Mongo 与 JDBC 双存储引擎共享。
 */
public final class ControlEventCursorCodec {

    public static final int CURSOR_SHARD_COUNT = 64;
    public static final int MAX_TARGETS_PER_EVENT = 200;
    public static final int DEFAULT_CURSOR_RESERVE_BATCH = 256;

    private ControlEventCursorCodec() {
    }

    public static int cursorShard(String targetUserId) {
        return Math.floorMod(targetUserId.hashCode(), CURSOR_SHARD_COUNT);
    }

    public static long encodeCursor(long localCursor, int shardId) {
        if (localCursor > (Long.MAX_VALUE - shardId) / CURSOR_SHARD_COUNT) {
            throw new IllegalStateException("Conversation control event cursor exhausted");
        }
        return localCursor * CURSOR_SHARD_COUNT + shardId;
    }

    /**
     * 从稳定游标反解所属游标分片（0..63），供分片集群单分片路由使用。
     */
    public static int decodeShard(long cursor) {
        return (int) Math.floorMod(cursor, CURSOR_SHARD_COUNT);
    }

    public static List<List<String>> partitionTargets(List<String> targetUserIds) {
        Map<Integer, List<String>> byShard = new TreeMap<>();
        targetUserIds.stream().distinct().forEach(target ->
                byShard.computeIfAbsent(cursorShard(target), ignored -> new ArrayList<>()).add(target));
        List<List<String>> partitions = new ArrayList<>();
        for (List<String> shardTargets : byShard.values()) {
            shardTargets.sort(String::compareTo);
            for (int offset = 0; offset < shardTargets.size(); offset += MAX_TARGETS_PER_EVENT) {
                partitions.add(new ArrayList<>(shardTargets.subList(
                        offset, Math.min(offset + MAX_TARGETS_PER_EVENT, shardTargets.size()))));
            }
        }
        return partitions;
    }
}
