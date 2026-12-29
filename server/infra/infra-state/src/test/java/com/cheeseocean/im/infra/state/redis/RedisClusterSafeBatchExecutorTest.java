package com.cheeseocean.im.infra.state.redis;

import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor.LuaInvocation;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisNoScriptException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisHashCommands;
import org.springframework.data.redis.connection.RedisScriptingCommands;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link RedisClusterSafeBatchExecutor} 在 Redis Cluster 与 Standalone 下的批量执行、
 * {@code EVALSHA} 优先与 {@code NOSCRIPT} 回退语义。
 *
 * @author xxxcrel
 */
class RedisClusterSafeBatchExecutorTest {

    @Test
    @SuppressWarnings("unchecked")
    void clusterLuaBatchShouldUseEvalShaAndFallbackOnlyFailedShardsWithoutPipeline() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(template.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });

        DefaultRedisScript<Long> script = new DefaultRedisScript<>("return 1", Long.class);
        RedisFuture<Object> okFuture = completedFuture(1L);
        RedisFuture<Object> noScriptFuture = failedFuture(new RedisNoScriptException("NOSCRIPT No matching script"));
        RedisFuture<Object> retryOkFuture = completedFuture(2L);

        when(async.evalsha(eq(script.getSha1()), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class)))
                .thenReturn(okFuture, noScriptFuture);
        when(async.eval(eq(script.getScriptAsString()), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class)))
                .thenReturn(retryOkFuture);

        List<Object> results = RedisClusterSafeBatchExecutor.executeLuaBatch(
                template,
                script,
                ReturnType.INTEGER,
                List.of(
                        new LuaInvocation(List.of("k1"), List.of("a1")),
                        new LuaInvocation(List.of("k2"), List.of("a2"))));

        assertEquals(List.of(1L, 2L), results);
        verify(clusterConn, never()).openPipeline();
        verify(async, times(2)).evalsha(eq(script.getSha1()), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class));
        verify(async, times(1)).eval(eq(script.getScriptAsString()), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void clusterGetsSetsAndDeletesShouldUseAsyncCommandsWithoutPipeline() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(template.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });

        RedisFuture<byte[]> f1 = completedFuture("v1".getBytes(StandardCharsets.UTF_8));
        RedisFuture<byte[]> f2 = completedFuture(null);
        RedisFuture<byte[]> f3 = completedFuture("v3".getBytes(StandardCharsets.UTF_8));
        RedisFuture<String> okSet = completedFuture("OK");
        RedisFuture<Long> okDel = completedFuture(1L);

        when(async.get(any(byte[].class))).thenReturn(f1, f2, f3);
        when(async.set(any(byte[].class), any(byte[].class), any(SetArgs.class))).thenReturn(okSet);
        when(async.del(any(byte[][].class))).thenReturn(okDel);

        List<String> gets = RedisClusterSafeBatchExecutor.executeGets(template, List.of("k1", "k2", "k3"));
        assertEquals(3, gets.size());
        assertEquals("v1", gets.get(0));
        assertNull(gets.get(1));
        assertEquals("v3", gets.get(2));

        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("k1", "v1");
        entries.put("k2", "v2");
        RedisClusterSafeBatchExecutor.executeSets(template, entries, Duration.ofSeconds(30));
        RedisClusterSafeBatchExecutor.executeDeletes(template, List.of("k1", "k2"));

        verify(clusterConn, never()).openPipeline();
        verify(async, times(2)).set(any(byte[].class), any(byte[].class), any(SetArgs.class));
        verify(async, times(2)).del(any(byte[][].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void hashFieldGetsAndDeletesShouldSupportClusterAsyncAndStandalonePipeline() {
        StringRedisTemplate clusterTemplate = mock(StringRedisTemplate.class);
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(clusterTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });

        RedisFuture<byte[]> hf1 = completedFuture("12".getBytes(StandardCharsets.UTF_8));
        RedisFuture<byte[]> hf2 = completedFuture(null);
        RedisFuture<Long> hdelOk = completedFuture(1L);
        when(async.hget(any(byte[].class), any(byte[].class))).thenReturn(hf1, hf2);
        when(async.hdel(any(byte[].class), any(byte[][].class))).thenReturn(hdelOk);

        List<String> clusterGets = RedisClusterSafeBatchExecutor.executeHashFieldGets(
                clusterTemplate, List.of("uc:s:u1:c1", "uc:s:u1:c2"), "m");
        assertEquals(2, clusterGets.size());
        assertEquals("12", clusterGets.get(0));
        assertNull(clusterGets.get(1));

        RedisClusterSafeBatchExecutor.executeHashFieldDeletes(
                clusterTemplate, List.of("uc:s:u1:c1", "uc:s:u2:c1"), "u");
        verify(clusterConn, never()).openPipeline();
        verify(async, times(2)).hget(any(byte[].class), any(byte[].class));
        verify(async, times(2)).hdel(any(byte[].class), any(byte[][].class));

        StringRedisTemplate standaloneTemplate = mock(StringRedisTemplate.class);
        RedisConnection standaloneConn = mock(RedisConnection.class);
        RedisHashCommands hashCommands = mock(RedisHashCommands.class);
        when(standaloneConn.hashCommands()).thenReturn(hashCommands);
        when(standaloneTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(standaloneConn);
        });
        when(standaloneConn.closePipeline())
                .thenReturn(Arrays.asList("9".getBytes(StandardCharsets.UTF_8), null))
                .thenReturn(List.of(1L, 1L));

        List<String> standaloneGets = RedisClusterSafeBatchExecutor.executeHashFieldGets(
                standaloneTemplate, List.of("uc:s:u1:c1", "uc:s:u1:c2"), "r");
        assertEquals(2, standaloneGets.size());
        assertEquals("9", standaloneGets.get(0));
        assertNull(standaloneGets.get(1));

        RedisClusterSafeBatchExecutor.executeHashFieldDeletes(
                standaloneTemplate, List.of("uc:s:u1:c1", "uc:s:u2:c1"), "u");
        verify(standaloneConn, times(2)).openPipeline();
        verify(hashCommands, times(2)).hGet(any(byte[].class), any(byte[].class));
        verify(hashCommands, times(2)).hDel(any(byte[].class), any(byte[][].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void standaloneLuaBatchShouldLoadScriptOnceOnNoScriptAndRetryPipeline() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        RedisConnection standaloneConn = mock(RedisConnection.class);
        RedisScriptingCommands scripting = mock(RedisScriptingCommands.class);
        when(standaloneConn.scriptingCommands()).thenReturn(scripting);
        when(template.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(standaloneConn);
        });
        when(standaloneConn.closePipeline())
                .thenReturn(List.of(new RedisNoScriptException("NOSCRIPT"), new RedisNoScriptException("NOSCRIPT")))
                .thenReturn(List.of(1L, 1L));

        DefaultRedisScript<Long> script = new DefaultRedisScript<>("return 1", Long.class);
        List<Object> results = RedisClusterSafeBatchExecutor.executeLuaBatch(
                template,
                script,
                ReturnType.INTEGER,
                List.of(
                        new LuaInvocation(List.of("k1"), List.of("a1")),
                        new LuaInvocation(List.of("k2"), List.of("a2"))));

        assertEquals(List.of(1L, 1L), results);
        verify(standaloneConn, times(2)).openPipeline();
        verify(scripting, times(1)).scriptLoad(any(byte[].class));
        verify(scripting, times(4)).evalSha(eq(script.getSha1()), eq(ReturnType.INTEGER), anyInt(), any(byte[][].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void standaloneLettuceConnectionShouldReuseSharedAsyncCommandsWithoutOpenPipeline() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        RedisConnection standaloneLettuceConn = mock(RedisConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        when(standaloneLettuceConn.getNativeConnection()).thenReturn(async);
        when(template.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(standaloneLettuceConn);
        });

        DefaultRedisScript<Long> script = new DefaultRedisScript<>("return 1", Long.class);
        RedisFuture<Object> f1 = completedFuture(10L);
        RedisFuture<Object> f2 = completedFuture(20L);
        when(async.evalsha(eq(script.getSha1()), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class)))
                .thenReturn(f1, f2);

        List<Object> results = RedisClusterSafeBatchExecutor.executeLuaBatch(
                template,
                script,
                ReturnType.INTEGER,
                List.of(
                        new LuaInvocation(List.of("k1"), List.of("a1")),
                        new LuaInvocation(List.of("k2"), List.of("a2"))));

        assertEquals(List.of(10L, 20L), results);
        verify(standaloneLettuceConn, never()).openPipeline();
    }

    private static <T> RedisFuture<T> completedFuture(T value) {
        return wrapFuture(CompletableFuture.completedFuture(value));
    }

    private static <T> RedisFuture<T> failedFuture(Throwable cause) {
        CompletableFuture<T> future = new CompletableFuture<>();
        future.completeExceptionally(cause);
        return wrapFuture(future);
    }

    @SuppressWarnings("unchecked")
    private static <T> RedisFuture<T> wrapFuture(CompletableFuture<T> delegate) {
        RedisFuture<T> future = mock(RedisFuture.class);
        try {
            when(future.get(anyLong(), any(TimeUnit.class))).thenAnswer(inv -> {
                try {
                    return delegate.get(inv.getArgument(0), inv.getArgument(1));
                } catch (ExecutionException e) {
                    throw e;
                }
            });
        } catch (Exception exception) {
            throw new AssertionError(exception);
        }
        return future;
    }
}
