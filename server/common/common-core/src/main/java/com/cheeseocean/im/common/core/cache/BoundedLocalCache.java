package com.cheeseocean.im.common.core.cache;

import java.util.Iterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 零外部依赖的进程内有界 TTL 本地缓存，内置 {@link AtomicBoolean} 单飞驱逐护栏。
 *
 * <p>超限时先清理过期项，仍超上限则按比例淘汰，避免多线程并发迭代清理造成 CPU 尖峰。</p>
 */
public final class BoundedLocalCache<K, V> {

    private final ConcurrentHashMap<K, Entry<V>> store = new ConcurrentHashMap<>();
    private final AtomicBoolean evicting = new AtomicBoolean(false);
    private final int maxEntries;
    private final int evictionFractionDivisor;

    public BoundedLocalCache(int maxEntries) {
        this(maxEntries, 4);
    }

    public BoundedLocalCache(int maxEntries, int evictionFractionDivisor) {
        this.maxEntries = Math.max(1, maxEntries);
        this.evictionFractionDivisor = Math.max(2, evictionFractionDivisor);
    }

    public V getIfPresent(K key, long nowMillis) {
        if (key == null) {
            return null;
        }
        Entry<V> entry = store.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.expiresAtMillis() <= nowMillis) {
            store.remove(key, entry);
            return null;
        }
        return entry.value();
    }

    public void put(K key, V value, long ttlMillis, long nowMillis) {
        if (key == null || value == null || ttlMillis <= 0L) {
            return;
        }
        evictIfNeeded(nowMillis);
        store.put(key, new Entry<>(value, nowMillis + ttlMillis));
    }

    public void putWithDeadline(K key, V value, long expiresAtMillis, long nowMillis) {
        if (key == null || value == null || expiresAtMillis <= nowMillis) {
            return;
        }
        evictIfNeeded(nowMillis);
        store.put(key, new Entry<>(value, expiresAtMillis));
    }

    public void invalidate(K key) {
        if (key != null) {
            store.remove(key);
        }
    }

    public void clear() {
        store.clear();
    }

    public int size() {
        return store.size();
    }

    private void evictIfNeeded(long nowMillis) {
        if (store.size() < maxEntries || !evicting.compareAndSet(false, true)) {
            return;
        }
        try {
            store.entrySet().removeIf(entry -> entry.getValue().expiresAtMillis() <= nowMillis);
            if (store.size() >= maxEntries) {
                int targetRemove = Math.max(1, maxEntries / evictionFractionDivisor);
                Iterator<K> iterator = store.keySet().iterator();
                int removed = 0;
                while (iterator.hasNext() && removed < targetRemove) {
                    iterator.next();
                    iterator.remove();
                    removed++;
                }
            }
        } finally {
            evicting.set(false);
        }
    }

    private record Entry<V>(V value, long expiresAtMillis) {
    }
}
