package com.cheeseocean.im.common.core.concurrent;

/**
 * Murmur3 fmix32 哈希雪崩混合工具，用于连接/会话/分区键的均匀分片与确定性抖动分布。
 */
public final class HashMix {

    private HashMix() {
    }

    public static int fmix32(int hash) {
        hash ^= (hash >>> 16);
        hash *= 0x85ebca6b;
        hash ^= (hash >>> 13);
        hash *= 0xc2b2ae35;
        hash ^= (hash >>> 16);
        return hash;
    }

    public static int shardIndex(String key, int shardCount) {
        return Math.floorMod(fmix32(key == null ? 0 : key.hashCode()), shardCount);
    }
}
