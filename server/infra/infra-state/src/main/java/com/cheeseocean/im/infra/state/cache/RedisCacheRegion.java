package com.cheeseocean.im.infra.state.cache;

import com.cheeseocean.im.common.core.cache.CacheRegion;

import com.fasterxml.jackson.databind.JavaType;

import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * StringRedisTemplate 支撑的类型化缓存区域。
 *
 * @author xxxcrel
 */
final class RedisCacheRegion<T> implements CacheRegion<T> {

    private final RedisCacheStore store;
    private final String keyPrefix;
    private final JavaType valueType;
    private final Duration ttl;
    private final ConcurrentHashMap<String, CompletableFuture<T>> inFlightLoads = new ConcurrentHashMap<>();

    RedisCacheRegion(RedisCacheStore store, String keyPrefix, JavaType valueType, Duration ttl) {
        this.store = Objects.requireNonNull(store, "store");
        this.keyPrefix = Objects.requireNonNull(keyPrefix, "keyPrefix");
        this.valueType = Objects.requireNonNull(valueType, "valueType");
        this.ttl = Objects.requireNonNull(ttl, "ttl");
    }

    @Override
    public T get(String key) {
        return store.get(fullKey(key), valueType);
    }

    @Override
    public Map<String, T> getAll(Collection<String> keys) {
        return store.getAll(keys, this::fullKey, valueType);
    }

    @Override
    public T getOrLoad(String key, Supplier<T> loader) {
        Objects.requireNonNull(loader, "loader");
        T cached = get(key);
        if (cached != null) {
            return cached;
        }
        String flightKey = fullKey(key);
        CompletableFuture<T> created = new CompletableFuture<>();
        CompletableFuture<T> existing = inFlightLoads.putIfAbsent(flightKey, created);
        if (existing != null) {
            return existing.join();
        }
        try {
            T loaded = loader.get();
            if (loaded != null) {
                put(key, loaded);
            }
            created.complete(loaded);
            return loaded;
        } catch (Throwable throwable) {
            created.completeExceptionally(throwable);
            throw throwable;
        } finally {
            inFlightLoads.remove(flightKey, created);
        }
    }

    @Override
    public void put(String key, T value) {
        put(key, value, applyJitter(ttl));
    }

    @Override
    public void put(String key, T value, Duration valueTtl) {
        if (value == null) {
            evict(key);
            return;
        }
        store.put(fullKey(key), value, Objects.requireNonNull(valueTtl, "valueTtl"));
    }

    @Override
    public void putAll(Map<String, T> values) {
        store.putAll(values, this::fullKey, applyJitter(ttl));
    }

    private static Duration applyJitter(Duration baseTtl) {
        long millis = baseTtl.toMillis();
        if (millis < 10_000L) {
            return baseTtl;
        }
        long spread = Math.max(1L, millis / 10L);
        long jitter = ThreadLocalRandom.current().nextLong(-spread, spread + 1L);
        return Duration.ofMillis(Math.max(1_000L, millis + jitter));
    }

    @Override
    public void evict(String key) {
        store.evict(fullKey(key));
    }

    @Override
    public void evictAll(Collection<String> keys) {
        store.evictAll(keys, this::fullKey);
    }

    @Override
    public String name() {
        return keyPrefix;
    }

    private String fullKey(String key) {
        return keyPrefix + Objects.requireNonNull(key, "key");
    }
}
