package com.cheeseocean.im.infra.state.redis;

import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisNoScriptException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Redis Cluster 安全的批量执行器。
 *
 * <p>Standalone / Sentinel 模式下采用原生 pipeline 单 RTT 执行；Redis Cluster 模式下经
 * Lettuce {@link RedisClusterAsyncCommands} 跨槽异步扇出，避免触发 {@code executePipelined} 限制。
 * Lua 批执行默认走 {@code EVALSHA}，遇到 {@code NOSCRIPT} 时按分片自动加载脚本并重试。</p>
 *
 * @author xxxcrel
 */
public final class RedisClusterSafeBatchExecutor {

    private static final Duration DEFAULT_BATCH_TIMEOUT = Duration.ofSeconds(10);

    private RedisClusterSafeBatchExecutor() {
    }

    /**
     * 构造返回 {@code List<?>} 的 Lua 脚本定义，集中封装 Java 泛型类字面量转换。
     */
    @SuppressWarnings("unchecked")
    public static DefaultRedisScript<List<?>> listScript(String lua) {
        return new DefaultRedisScript<>(lua, (Class<List<?>>) (Class<?>) List.class);
    }

    /**
     * 单次 Lua 脚本调用参数，所有 {@code keys} 必须落在同一 Redis Cluster hash slot 内。
     */
    public record LuaInvocation(List<String> keys, List<String> args) {
        public LuaInvocation {
            keys = keys == null ? List.of() : List.copyOf(keys);
            args = args == null ? List.of() : List.copyOf(args);
        }
    }

    /**
     * 批量读取字符串值，返回结果与入参 {@code keys} 一一对应（缺失 key 位置为 {@code null}）。
     */
    public static List<String> executeGets(StringRedisTemplate redisTemplate, List<String> keys) {
        Objects.requireNonNull(redisTemplate, "redisTemplate");
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        List<String> result = executeByMode(
                redisTemplate,
                async -> executeAsyncGets(async, keys),
                cluster -> executeClusterSyncGets(cluster, keys),
                standalone -> executeStandaloneGets(standalone, keys));
        return result == null ? Collections.nCopies(keys.size(), null) : result;
    }

    /**
     * 批量读取多个 HASH 键的全部字段，返回结果与入参 {@code keys} 一一对应（缺失 key 对应空 Map）。
     *
     * <p>优先复用 Lettuce 共享异步连接并发扇出，避免 Standalone {@code openPipeline()} 触发独立连接频繁建连。</p>
     */
    public static List<Map<String, String>> executeHashGetAlls(
            StringRedisTemplate redisTemplate,
            List<String> keys) {
        Objects.requireNonNull(redisTemplate, "redisTemplate");
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        List<Map<String, String>> result = executeByMode(
                redisTemplate,
                async -> executeAsyncHashGetAlls(async, keys),
                cluster -> executeClusterSyncHashGetAlls(cluster, keys),
                standalone -> executeStandaloneHashGetAlls(standalone, keys));
        return result == null ? Collections.nCopies(keys.size(), Map.of()) : result;
    }

    /**
     * 批量读取多个 HASH 键的同一指定字段，返回结果与入参 {@code keys} 一一对应（缺失 key 或字段位置为 {@code null}）。
     */
    public static List<String> executeHashFieldGets(
            StringRedisTemplate redisTemplate,
            List<String> keys,
            String field) {
        Objects.requireNonNull(redisTemplate, "redisTemplate");
        Objects.requireNonNull(field, "field");
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        byte[] fieldBytes = utf8(field);
        List<String> result = executeByMode(
                redisTemplate,
                async -> executeAsyncHashFieldGets(async, keys, fieldBytes),
                cluster -> executeClusterSyncHashFieldGets(cluster, keys, fieldBytes),
                standalone -> executeStandaloneHashFieldGets(standalone, keys, fieldBytes));
        return result == null ? Collections.nCopies(keys.size(), null) : result;
    }

    /**
     * 批量写入字符串键值；当 {@code ttl} 大于 0 时附带毫秒级 TTL，否则写入永久 key。
     */
    public static void executeSets(
            StringRedisTemplate redisTemplate,
            Map<String, String> entries,
            Duration ttl) {
        Objects.requireNonNull(redisTemplate, "redisTemplate");
        if (entries == null || entries.isEmpty()) {
            return;
        }
        long ttlMillis = (ttl != null && !ttl.isZero() && !ttl.isNegative()) ? ttl.toMillis() : 0L;
        executeByMode(
                redisTemplate,
                async -> { executeAsyncSets(async, entries, ttlMillis); return null; },
                cluster -> { executeClusterSyncSets(cluster, entries, ttlMillis); return null; },
                standalone -> { executeStandaloneSets(standalone, entries, ttlMillis); return null; });
    }

    /**
     * 按单 key 语义批量删除，避免 Redis Cluster 跨 slot {@code DEL} 触发 {@code CROSSSLOT}。
     */
    public static void executeDeletes(StringRedisTemplate redisTemplate, List<String> keys) {
        Objects.requireNonNull(redisTemplate, "redisTemplate");
        if (keys == null || keys.isEmpty()) {
            return;
        }
        executeByMode(
                redisTemplate,
                async -> { executeAsyncDeletes(async, keys); return null; },
                cluster -> { executeClusterSyncDeletes(cluster, keys); return null; },
                standalone -> { executeStandaloneDeletes(standalone, keys); return null; });
    }

    /**
     * 批量删除多个 HASH 键的同一指定字段，仅移除目标字段而不误删整个 HASH 键。
     */
    public static void executeHashFieldDeletes(
            StringRedisTemplate redisTemplate,
            List<String> keys,
            String field) {
        Objects.requireNonNull(redisTemplate, "redisTemplate");
        Objects.requireNonNull(field, "field");
        if (keys == null || keys.isEmpty()) {
            return;
        }
        byte[] fieldBytes = utf8(field);
        executeByMode(
                redisTemplate,
                async -> { executeAsyncHashFieldDeletes(async, keys, fieldBytes); return null; },
                cluster -> { executeClusterSyncHashFieldDeletes(cluster, keys, fieldBytes); return null; },
                standalone -> { executeStandaloneHashFieldDeletes(standalone, keys, fieldBytes); return null; });
    }

    /**
     * 批量执行同一段 Lua 脚本，优先走 {@code EVALSHA}，遇到 {@code NOSCRIPT} 自动加载并重试。
     */
    public static List<Object> executeLuaBatch(
            StringRedisTemplate redisTemplate,
            DefaultRedisScript<?> script,
            ReturnType returnType,
            List<LuaInvocation> invocations) {
        Objects.requireNonNull(redisTemplate, "redisTemplate");
        Objects.requireNonNull(script, "script");
        Objects.requireNonNull(returnType, "returnType");
        if (invocations == null || invocations.isEmpty()) {
            return List.of();
        }
        List<Object> results = executeByMode(
                redisTemplate,
                async -> executeAsyncLuaBatch(async, script, returnType, invocations),
                cluster -> executeClusterSyncLuaBatch(cluster, script, returnType, invocations),
                standalone -> executeStandaloneLuaBatch(standalone, script, returnType, invocations));
        return results == null ? List.of() : results;
    }

    private static <R> R executeByMode(
            StringRedisTemplate redisTemplate,
            Function<RedisClusterAsyncCommands<?, ?>, R> asyncFn,
            Function<RedisClusterConnection, R> clusterSyncFn,
            Function<RedisConnection, R> standaloneFn) {
        return redisTemplate.execute((RedisCallback<R>) connection -> {
            if (connection.getNativeConnection() instanceof RedisClusterAsyncCommands<?, ?> rawAsync) {
                return asyncFn.apply(rawAsync);
            }
            if (connection instanceof RedisClusterConnection clusterConnection) {
                return clusterSyncFn.apply(clusterConnection);
            }
            return standaloneFn.apply(connection);
        });
    }

    @SuppressWarnings("unchecked")
    private static List<String> executeAsyncGets(RedisClusterAsyncCommands<?, ?> rawAsync, List<String> keys) {
        RedisClusterAsyncCommands<byte[], byte[]> async =
                (RedisClusterAsyncCommands<byte[], byte[]>) rawAsync;
        List<RedisFuture<byte[]>> futures = new ArrayList<>(keys.size());
        for (String key : keys) {
            futures.add(async.get(utf8(key)));
        }
        long deadlineNanos = System.nanoTime() + DEFAULT_BATCH_TIMEOUT.toNanos();
        List<String> values = new ArrayList<>(keys.size());
        for (RedisFuture<byte[]> future : futures) {
            try {
                values.add(decodeUtf8(awaitFuture(future, deadlineNanos)));
            } catch (ExecutionException exception) {
                throw new IllegalStateException("Redis 异步批量 GET 失败", exception.getCause());
            }
        }
        return values;
    }

    private static List<String> executeClusterSyncGets(RedisClusterConnection connection, List<String> keys) {
        List<String> values = new ArrayList<>(keys.size());
        for (String key : keys) {
            values.add(decodeUtf8(connection.stringCommands().get(utf8(key))));
        }
        return values;
    }

    private static List<String> executeStandaloneGets(RedisConnection connection, List<String> keys) {
        if (keys.size() == 1) {
            return Collections.singletonList(decodeUtf8(connection.stringCommands().get(utf8(keys.get(0)))));
        }
        List<Object> raw = runStandalonePipeline(connection, () -> {
            for (String key : keys) {
                connection.stringCommands().get(utf8(key));
            }
        });
        List<String> values = new ArrayList<>(keys.size());
        for (Object item : raw) {
            values.add(decodeUtf8(item));
        }
        return values;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, String>> executeAsyncHashGetAlls(
            RedisClusterAsyncCommands<?, ?> rawAsync,
            List<String> keys) {
        RedisClusterAsyncCommands<byte[], byte[]> async =
                (RedisClusterAsyncCommands<byte[], byte[]>) rawAsync;
        List<RedisFuture<Map<byte[], byte[]>>> futures = new ArrayList<>(keys.size());
        for (String key : keys) {
            futures.add(async.hgetall(utf8(key)));
        }
        long deadlineNanos = System.nanoTime() + DEFAULT_BATCH_TIMEOUT.toNanos();
        List<Map<String, String>> values = new ArrayList<>(keys.size());
        for (RedisFuture<Map<byte[], byte[]>> future : futures) {
            try {
                values.add(decodeHash(awaitFuture(future, deadlineNanos)));
            } catch (ExecutionException exception) {
                throw new IllegalStateException("Redis 异步批量 HGETALL 失败", exception.getCause());
            }
        }
        return values;
    }

    private static List<Map<String, String>> executeClusterSyncHashGetAlls(
            RedisClusterConnection connection,
            List<String> keys) {
        List<Map<String, String>> values = new ArrayList<>(keys.size());
        for (String key : keys) {
            values.add(decodeHash(connection.hashCommands().hGetAll(utf8(key))));
        }
        return values;
    }

    private static List<Map<String, String>> executeStandaloneHashGetAlls(
            RedisConnection connection,
            List<String> keys) {
        if (keys.size() == 1) {
            return Collections.singletonList(decodeHash(connection.hashCommands().hGetAll(utf8(keys.get(0)))));
        }
        List<Object> raw = runStandalonePipeline(connection, () -> {
            for (String key : keys) {
                connection.hashCommands().hGetAll(utf8(key));
            }
        });
        List<Map<String, String>> values = new ArrayList<>(keys.size());
        for (Object item : raw) {
            values.add(decodeHash(item));
        }
        return values;
    }

    @SuppressWarnings("unchecked")
    private static List<String> executeAsyncHashFieldGets(
            RedisClusterAsyncCommands<?, ?> rawAsync,
            List<String> keys,
            byte[] fieldBytes) {
        RedisClusterAsyncCommands<byte[], byte[]> async =
                (RedisClusterAsyncCommands<byte[], byte[]>) rawAsync;
        List<RedisFuture<byte[]>> futures = new ArrayList<>(keys.size());
        for (String key : keys) {
            futures.add(async.hget(utf8(key), fieldBytes));
        }
        long deadlineNanos = System.nanoTime() + DEFAULT_BATCH_TIMEOUT.toNanos();
        List<String> values = new ArrayList<>(keys.size());
        for (RedisFuture<byte[]> future : futures) {
            try {
                values.add(decodeUtf8(awaitFuture(future, deadlineNanos)));
            } catch (ExecutionException exception) {
                throw new IllegalStateException("Redis 异步批量 HGET 失败", exception.getCause());
            }
        }
        return values;
    }

    private static List<String> executeClusterSyncHashFieldGets(
            RedisClusterConnection connection,
            List<String> keys,
            byte[] fieldBytes) {
        List<String> values = new ArrayList<>(keys.size());
        for (String key : keys) {
            values.add(decodeUtf8(connection.hashCommands().hGet(utf8(key), fieldBytes)));
        }
        return values;
    }

    private static List<String> executeStandaloneHashFieldGets(
            RedisConnection connection,
            List<String> keys,
            byte[] fieldBytes) {
        if (keys.size() == 1) {
            return Collections.singletonList(
                    decodeUtf8(connection.hashCommands().hGet(utf8(keys.get(0)), fieldBytes)));
        }
        List<Object> raw = runStandalonePipeline(connection, () -> {
            for (String key : keys) {
                connection.hashCommands().hGet(utf8(key), fieldBytes);
            }
        });
        List<String> values = new ArrayList<>(keys.size());
        for (Object item : raw) {
            values.add(decodeUtf8(item));
        }
        return values;
    }

    private static Map<String, String> decodeHash(Object raw) {
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) {
            return Map.of();
        }
        Map<String, String> decoded = new LinkedHashMap<>(map.size());
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String field = decodeUtf8(entry.getKey());
            if (field != null) {
                decoded.put(field, decodeUtf8(entry.getValue()));
            }
        }
        return decoded;
    }

    @SuppressWarnings("unchecked")
    private static void executeAsyncSets(
            RedisClusterAsyncCommands<?, ?> rawAsync,
            Map<String, String> entries,
            long ttlMillis) {
        RedisClusterAsyncCommands<byte[], byte[]> async =
                (RedisClusterAsyncCommands<byte[], byte[]>) rawAsync;
        List<RedisFuture<String>> futures = new ArrayList<>(entries.size());
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            byte[] keyBytes = utf8(entry.getKey());
            byte[] valueBytes = utf8(entry.getValue());
            if (ttlMillis > 0L) {
                futures.add(async.set(keyBytes, valueBytes, SetArgs.Builder.px(ttlMillis)));
            } else {
                futures.add(async.set(keyBytes, valueBytes));
            }
        }
        long deadlineNanos = System.nanoTime() + DEFAULT_BATCH_TIMEOUT.toNanos();
        for (RedisFuture<String> future : futures) {
            try {
                awaitFuture(future, deadlineNanos);
            } catch (ExecutionException exception) {
                throw new IllegalStateException("Redis 异步批量 SET 失败", exception.getCause());
            }
        }
    }

    private static void executeClusterSyncSets(
            RedisClusterConnection connection,
            Map<String, String> entries,
            long ttlMillis) {
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            byte[] keyBytes = utf8(entry.getKey());
            byte[] valueBytes = utf8(entry.getValue());
            if (ttlMillis > 0L) {
                connection.stringCommands().pSetEx(keyBytes, ttlMillis, valueBytes);
            } else {
                connection.stringCommands().set(keyBytes, valueBytes);
            }
        }
    }

    private static void executeStandaloneSets(
            RedisConnection connection,
            Map<String, String> entries,
            long ttlMillis) {
        if (entries.size() == 1) {
            Map.Entry<String, String> single = entries.entrySet().iterator().next();
            if (ttlMillis > 0L) {
                connection.stringCommands().pSetEx(utf8(single.getKey()), ttlMillis, utf8(single.getValue()));
            } else {
                connection.stringCommands().set(utf8(single.getKey()), utf8(single.getValue()));
            }
            return;
        }
        runStandalonePipeline(connection, () -> {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                if (ttlMillis > 0L) {
                    connection.stringCommands().pSetEx(utf8(entry.getKey()), ttlMillis, utf8(entry.getValue()));
                } else {
                    connection.stringCommands().set(utf8(entry.getKey()), utf8(entry.getValue()));
                }
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static void executeAsyncDeletes(RedisClusterAsyncCommands<?, ?> rawAsync, List<String> keys) {
        RedisClusterAsyncCommands<byte[], byte[]> async =
                (RedisClusterAsyncCommands<byte[], byte[]>) rawAsync;
        List<RedisFuture<Long>> futures = new ArrayList<>(keys.size());
        for (String key : keys) {
            futures.add(async.del(utf8(key)));
        }
        long deadlineNanos = System.nanoTime() + DEFAULT_BATCH_TIMEOUT.toNanos();
        for (RedisFuture<Long> future : futures) {
            try {
                awaitFuture(future, deadlineNanos);
            } catch (ExecutionException exception) {
                throw new IllegalStateException("Redis 异步批量 DEL 失败", exception.getCause());
            }
        }
    }

    private static void executeClusterSyncDeletes(RedisClusterConnection connection, List<String> keys) {
        for (String key : keys) {
            connection.keyCommands().del(utf8(key));
        }
    }

    private static void executeStandaloneDeletes(RedisConnection connection, List<String> keys) {
        if (keys.size() == 1) {
            connection.keyCommands().del(utf8(keys.get(0)));
            return;
        }
        runStandalonePipeline(connection, () -> {
            for (String key : keys) {
                connection.keyCommands().del(utf8(key));
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static void executeAsyncHashFieldDeletes(
            RedisClusterAsyncCommands<?, ?> rawAsync,
            List<String> keys,
            byte[] fieldBytes) {
        RedisClusterAsyncCommands<byte[], byte[]> async =
                (RedisClusterAsyncCommands<byte[], byte[]>) rawAsync;
        List<RedisFuture<Long>> futures = new ArrayList<>(keys.size());
        for (String key : keys) {
            futures.add(async.hdel(utf8(key), fieldBytes));
        }
        long deadlineNanos = System.nanoTime() + DEFAULT_BATCH_TIMEOUT.toNanos();
        for (RedisFuture<Long> future : futures) {
            try {
                awaitFuture(future, deadlineNanos);
            } catch (ExecutionException exception) {
                throw new IllegalStateException("Redis 异步批量 HDEL 失败", exception.getCause());
            }
        }
    }

    private static void executeClusterSyncHashFieldDeletes(
            RedisClusterConnection connection,
            List<String> keys,
            byte[] fieldBytes) {
        for (String key : keys) {
            connection.hashCommands().hDel(utf8(key), fieldBytes);
        }
    }

    private static void executeStandaloneHashFieldDeletes(
            RedisConnection connection,
            List<String> keys,
            byte[] fieldBytes) {
        if (keys.size() == 1) {
            connection.hashCommands().hDel(utf8(keys.get(0)), fieldBytes);
            return;
        }
        runStandalonePipeline(connection, () -> {
            for (String key : keys) {
                connection.hashCommands().hDel(utf8(key), fieldBytes);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static List<Object> executeAsyncLuaBatch(
            RedisClusterAsyncCommands<?, ?> rawAsync,
            DefaultRedisScript<?> script,
            ReturnType returnType,
            List<LuaInvocation> invocations) {
        String sha1 = script.getSha1();
        String scriptText = script.getScriptAsString();
        RedisClusterAsyncCommands<byte[], byte[]> async =
                (RedisClusterAsyncCommands<byte[], byte[]>) rawAsync;
        ScriptOutputType outputType = toScriptOutputType(returnType);
        List<RedisFuture<Object>> futures = new ArrayList<>(invocations.size());
        for (LuaInvocation invocation : invocations) {
            futures.add(async.evalsha(sha1, outputType,
                    toByteArrays(invocation.keys()), toByteArrays(invocation.args())));
        }
        List<Object> results = new ArrayList<>(Collections.nCopies(invocations.size(), null));
        List<Integer> noScriptIndices = new ArrayList<>();
        long deadlineNanos = System.nanoTime() + DEFAULT_BATCH_TIMEOUT.toNanos();
        for (int index = 0; index < futures.size(); index++) {
            try {
                results.set(index, awaitFuture(futures.get(index), deadlineNanos));
            } catch (ExecutionException exception) {
                if (isNoScript(exception.getCause())) {
                    noScriptIndices.add(index);
                } else {
                    throw new IllegalStateException("Redis 异步批量 EVALSHA 失败", exception.getCause());
                }
            }
        }
        if (!noScriptIndices.isEmpty()) {
            List<RedisFuture<Object>> retryFutures = new ArrayList<>(noScriptIndices.size());
            for (int index : noScriptIndices) {
                LuaInvocation invocation = invocations.get(index);
                retryFutures.add(async.eval(scriptText, outputType,
                        toByteArrays(invocation.keys()), toByteArrays(invocation.args())));
            }
            long retryDeadlineNanos = System.nanoTime() + DEFAULT_BATCH_TIMEOUT.toNanos();
            for (int i = 0; i < noScriptIndices.size(); i++) {
                try {
                    results.set(noScriptIndices.get(i), awaitFuture(retryFutures.get(i), retryDeadlineNanos));
                } catch (ExecutionException exception) {
                    throw new IllegalStateException("Redis NOSCRIPT 回退执行失败", exception.getCause());
                }
            }
        }
        return results;
    }

    private static List<Object> executeClusterSyncLuaBatch(
            RedisClusterConnection connection,
            DefaultRedisScript<?> script,
            ReturnType returnType,
            List<LuaInvocation> invocations) {
        String sha1 = script.getSha1();
        byte[] scriptBytes = utf8(script.getScriptAsString());
        List<Object> results = new ArrayList<>(invocations.size());
        for (LuaInvocation invocation : invocations) {
            results.add(evalSingleWithFallback(connection, sha1, scriptBytes, returnType, invocation));
        }
        return results;
    }

    private static List<Object> executeStandaloneLuaBatch(
            RedisConnection connection,
            DefaultRedisScript<?> script,
            ReturnType returnType,
            List<LuaInvocation> invocations) {
        String sha1 = script.getSha1();
        byte[] scriptBytes = utf8(script.getScriptAsString());
        if (invocations.size() == 1) {
            return Collections.singletonList(
                    evalSingleWithFallback(connection, sha1, scriptBytes, returnType, invocations.get(0)));
        }
        try {
            List<Object> results = runStandaloneEvalShaPipeline(connection, sha1, returnType, invocations);
            if (containsNoScriptResult(results)) {
                connection.scriptingCommands().scriptLoad(scriptBytes);
                results = runStandaloneEvalShaPipeline(connection, sha1, returnType, invocations);
            }
            validatePipelineResults(results);
            return results;
        } catch (RuntimeException exception) {
            if (!isNoScript(exception)) {
                throw exception;
            }
            connection.scriptingCommands().scriptLoad(scriptBytes);
            List<Object> results = runStandaloneEvalShaPipeline(connection, sha1, returnType, invocations);
            validatePipelineResults(results);
            return results;
        }
    }

    private static List<Object> runStandaloneEvalShaPipeline(
            RedisConnection connection,
            String sha1,
            ReturnType returnType,
            List<LuaInvocation> invocations) {
        return runStandalonePipeline(connection, () -> {
            for (LuaInvocation invocation : invocations) {
                connection.scriptingCommands().evalSha(
                        sha1,
                        returnType,
                        invocation.keys().size(),
                        toCombinedByteArrays(invocation));
            }
        });
    }

    private static Object evalSingleWithFallback(
            RedisConnection connection,
            String sha1,
            byte[] scriptBytes,
            ReturnType returnType,
            LuaInvocation invocation) {
        byte[][] keysAndArgs = toCombinedByteArrays(invocation);
        try {
            return connection.scriptingCommands().evalSha(sha1, returnType, invocation.keys().size(), keysAndArgs);
        } catch (RuntimeException exception) {
            if (!isNoScript(exception)) {
                throw exception;
            }
            return connection.scriptingCommands().eval(scriptBytes, returnType, invocation.keys().size(), keysAndArgs);
        }
    }

    private static List<Object> runStandalonePipeline(RedisConnection connection, Runnable enqueueCommands) {
        connection.openPipeline();
        boolean closed = false;
        try {
            enqueueCommands.run();
            List<Object> results = connection.closePipeline();
            closed = true;
            return results == null ? List.of() : results;
        } finally {
            if (!closed && connection.isPipelined()) {
                try {
                    connection.closePipeline();
                } catch (RuntimeException ignored) {
                    // 清理异常不覆盖主异常
                }
            }
        }
    }

    private static boolean containsNoScriptResult(List<Object> results) {
        for (Object item : results) {
            if (item instanceof Throwable throwable && isNoScript(throwable)) {
                return true;
            }
        }
        return false;
    }

    private static void validatePipelineResults(List<Object> results) {
        for (Object item : results) {
            if (item instanceof Throwable throwable) {
                throw new IllegalStateException("Redis pipeline Lua 执行失败", throwable);
            }
        }
    }

    private static <T> T awaitFuture(RedisFuture<T> future, long deadlineNanos) throws ExecutionException {
        long remainingNanos = Math.max(1L, deadlineNanos - System.nanoTime());
        try {
            return future.get(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 Redis Cluster 批量执行被中断", exception);
        } catch (TimeoutException exception) {
            throw new IllegalStateException("等待 Redis Cluster 批量执行超时", exception);
        }
    }

    private static boolean isNoScript(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor != null) {
            if (cursor instanceof RedisNoScriptException) {
                return true;
            }
            String message = cursor.getMessage();
            if (message != null && message.contains("NOSCRIPT")) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static ScriptOutputType toScriptOutputType(ReturnType returnType) {
        return switch (returnType) {
            case BOOLEAN -> ScriptOutputType.BOOLEAN;
            case INTEGER -> ScriptOutputType.INTEGER;
            case MULTI -> ScriptOutputType.MULTI;
            case STATUS -> ScriptOutputType.STATUS;
            case VALUE -> ScriptOutputType.VALUE;
        };
    }

    private static byte[][] toByteArrays(List<String> values) {
        byte[][] encoded = new byte[values.size()][];
        for (int index = 0; index < values.size(); index++) {
            encoded[index] = utf8(values.get(index));
        }
        return encoded;
    }

    private static byte[][] toCombinedByteArrays(LuaInvocation invocation) {
        int keyCount = invocation.keys().size();
        int argCount = invocation.args().size();
        byte[][] combined = new byte[keyCount + argCount][];
        for (int i = 0; i < keyCount; i++) {
            combined[i] = utf8(invocation.keys().get(i));
        }
        for (int i = 0; i < argCount; i++) {
            combined[keyCount + i] = utf8(invocation.args().get(i));
        }
        return combined;
    }

    private static byte[] utf8(String value) {
        return value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
    }

    private static String decodeUtf8(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(value);
    }
}
