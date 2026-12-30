package com.cheeseocean.im.infra.state.route;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.route.RouteHeartbeat;
import com.cheeseocean.im.common.core.store.route.RouteUnregister;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 单元测试覆盖 {@link RedisOnlineRouteService} 的 register/refresh/unregister/findByUser 行为。
 *
 * <p>策略：通过 Mockito 模拟 {@link StringRedisTemplate} 与 {@link HashOperations}，
 * 验证 (a) 写路径调用 Lua 脚本时传入正确的 key/argv（保证原子性走脚本、而非 read-modify-write），
 * (b) 读路径能够正确解析 HASH 中 route:* / heartbeat:* 双字段并合并心跳时间戳。
 * 真实 Redis 上的 Lua 反序列化端到端由集成测试覆盖。
 *
 * @author xxxcrel
 */
class RedisOnlineRouteServiceTest {

    private static final Duration TTL = Duration.ofMinutes(30);

    private StringRedisTemplate redisTemplate;
    private HashOperations<String, Object, Object> hashOps;
    private RedisOnlineRouteService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        service = new RedisOnlineRouteService(redisTemplate, new ObjectMapper(), TTL, () -> 1_000_000L);
    }

    @Test
    void registerShouldExecuteLuaScriptWithRouteAndHeartbeatArgs() {
        RouteSnapshot snapshot = new RouteSnapshot();
        snapshot.setUserId("u1");
        snapshot.setDeviceId("ios-1");
        snapshot.setGatewayNode("gateway-a");
        snapshot.setConnectedAt(100L);
        snapshot.setHeartbeatAt(200L);

        service.register(snapshot);

        // 验证写路径必走 Lua，ARGV 同时保存 connectionId，供迟到心跳/注销做原子身份校验。
        verify(redisTemplate).execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineUser("u1"))),
                eq("ios-1"),
                any(String.class),
                eq("200"),
                eq(String.valueOf(TTL.toSeconds())),
                eq(""));
    }

    @Test
    void registerShouldFallbackToConnectedAtWhenHeartbeatMissing() {
        RouteSnapshot snapshot = new RouteSnapshot();
        snapshot.setUserId("u1");
        snapshot.setDeviceId("ios-1");
        snapshot.setGatewayNode("gateway-a");
        snapshot.setConnectedAt(100L);

        service.register(snapshot);

        verify(redisTemplate).execute(
                anyLongScript(),
                anyList(),
                eq("ios-1"),
                any(String.class),
                eq("100"),
                eq(String.valueOf(TTL.toSeconds())),
                eq(""));
    }

    @Test
    void registerShouldSkipWhenUserOrDeviceIdNull() {
        RouteSnapshot snapshot = new RouteSnapshot();
        snapshot.setUserId(null);
        snapshot.setDeviceId("ios-1");

        service.register(snapshot);

        // 校验既没有调用 Lua 脚本，也没有访问 Redis HASH（提前 return 应跳过所有 IO）
        verify(redisTemplate, Mockito.never())
                .execute(anyLongScript(), anyList(), any(), any(), any(), any(), any());
        Mockito.verifyNoInteractions(hashOps);
    }

    @Test
    void unregisterShouldExecuteLuaScriptToDeleteRouteAndHeartbeat() throws Exception {
        RouteSnapshot stored = new RouteSnapshot();
        stored.setUserId("u1");
        stored.setConnectionId("conn-1");
        stored.setDeviceId("ios-1");
        stored.setSessionId("sess-1");
        when(hashOps.get(RedisKeys.onlineUser("u1"), "route:ios-1"))
                .thenReturn(new ObjectMapper().writeValueAsString(stored));
        when(redisTemplate.execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineUser("u1"))),
                eq("ios-1"),
                eq(String.valueOf(TTL.toSeconds())),
                eq("conn-1"))).thenReturn(1L);

        service.unregister("u1", "ios-1", "conn-1");

        verify(redisTemplate).execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineUser("u1"))),
                eq("ios-1"),
                eq(String.valueOf(TTL.toSeconds())),
                eq("conn-1"));
        verify(redisTemplate).execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineSession("sess-1"))),
                eq("u1:ios-1"),
                eq("conn-1"));
    }

    @Test
    void unregisterWithStaleConnectionIdMustNotDeleteNewRouteOrSession() throws Exception {
        RouteSnapshot current = new RouteSnapshot();
        current.setUserId("u1");
        current.setConnectionId("conn-new");
        current.setDeviceId("ios-1");
        current.setSessionId("sess-1");
        when(hashOps.get(RedisKeys.onlineUser("u1"), "route:ios-1"))
                .thenReturn(new ObjectMapper().writeValueAsString(current));

        service.unregister("u1", "ios-1", "conn-old");

        verify(redisTemplate, never()).execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineUser("u1"))),
                any(),
                any(),
                any());
        verify(redisTemplate, never()).execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineSession("sess-1"))),
                any(),
                any());
    }

    @Test
    void registerWithSessionIdShouldWriteSessionIndexAtomicallyViaLua() {
        RouteSnapshot snapshot = new RouteSnapshot();
        snapshot.setUserId("u1");
        snapshot.setDeviceId("ios-1");
        snapshot.setSessionId("sess-1");
        snapshot.setConnectionId("conn-1");
        snapshot.setGatewayNode("gateway-a");
        snapshot.setConnectedAt(100L);
        snapshot.setHeartbeatAt(200L);

        service.register(snapshot);

        verify(redisTemplate).execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineSession("sess-1"))),
                eq("u1:ios-1"),
                any(String.class),
                eq("200"),
                eq("conn-1"),
                eq(String.valueOf(TTL.toSeconds())));
        verify(hashOps, never()).put(any(), any(), any());
    }

    @Test
    void findByUserShouldMergeRouteJsonAndHeartbeatField() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        RouteSnapshot stored = new RouteSnapshot();
        stored.setUserId("u1");
        stored.setDeviceId("ios-1");
        stored.setGatewayNode("gateway-a");
        stored.setConnectedAt(100L);
        stored.setHeartbeatAt(200L);

        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("route:ios-1", mapper.writeValueAsString(stored));
        entries.put("heartbeat:ios-1", "777");
        when(hashOps.entries(RedisKeys.onlineUser("u1"))).thenReturn(entries);

        List<RouteSnapshot> result = service.findByUser("u1");

        assertEquals(1, result.size());
        RouteSnapshot snapshot = result.get(0);
        assertNotNull(snapshot);
        assertEquals("u1", snapshot.getUserId());
        assertEquals("ios-1", snapshot.getDeviceId());
        assertEquals("gateway-a", snapshot.getGatewayNode());
        assertEquals(100L, snapshot.getConnectedAt());
        // heartbeat 应被 HASH 中的心跳字段覆盖，证明心跳字段被合并
        assertEquals(777L, snapshot.getHeartbeatAt());
    }

    @Test
    void findByUserShouldReturnEmptyWhenKeyMissing() {
        when(hashOps.entries(RedisKeys.onlineUser("u1"))).thenReturn(new HashMap<>());

        assertTrue(service.findByUser("u1").isEmpty());
    }

    @Test
    void findByUserShouldSortByDeviceId() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        RouteSnapshot first = new RouteSnapshot();
        first.setUserId("u1");
        first.setDeviceId("zzz-1");
        first.setHeartbeatAt(999_999L);
        RouteSnapshot second = new RouteSnapshot();
        second.setUserId("u1");
        second.setDeviceId("aaa-1");
        second.setHeartbeatAt(999_999L);

        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("route:zzz-1", mapper.writeValueAsString(first));
        entries.put("route:aaa-1", mapper.writeValueAsString(second));
        when(hashOps.entries(RedisKeys.onlineUser("u1"))).thenReturn(entries);

        List<RouteSnapshot> result = service.findByUser("u1");

        assertEquals(2, result.size());
        assertEquals("aaa-1", result.get(0).getDeviceId());
        assertEquals("zzz-1", result.get(1).getDeviceId());
    }

    @Test
    void findBySessionShouldReturnAllRouteSnapshots() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        RouteSnapshot first = new RouteSnapshot();
        first.setUserId("u1");
        first.setSessionId("sess-1");
        first.setDeviceId("ios-1");
        first.setGatewayNode("node-a");
        first.setHeartbeatAt(999_999L);
        RouteSnapshot second = new RouteSnapshot();
        second.setUserId("u1");
        second.setSessionId("sess-1");
        second.setDeviceId("android-1");
        second.setGatewayNode("node-b");
        second.setHeartbeatAt(999_999L);

        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("u1:ios-1", mapper.writeValueAsString(first));
        entries.put("u1:android-1", mapper.writeValueAsString(second));
        when(hashOps.entries(RedisKeys.onlineSession("sess-1"))).thenReturn(entries);

        List<RouteSnapshot> result = service.findBySession("sess-1");

        assertEquals(2, result.size());
        assertEquals("android-1", result.get(0).getDeviceId());
        assertEquals("node-b", result.get(0).getGatewayNode());
        assertEquals("ios-1", result.get(1).getDeviceId());
        assertEquals("node-a", result.get(1).getGatewayNode());
    }

    @Test
    void findByUserShouldTolerateMalformedRouteEntry() {
        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("route:ios-1", "{not json");
        entries.put("heartbeat:ios-1", "777");
        when(hashOps.entries(RedisKeys.onlineUser("u1"))).thenReturn(entries);

        // 解析失败不应抛异常，仅返回空
        assertTrue(service.findByUser("u1").isEmpty());
    }

    @Test
    void findByUserShouldFilterAndCleanOnlyStaleDeviceRoute() throws Exception {
        service = new RedisOnlineRouteService(redisTemplate, new ObjectMapper(), TTL,
                () -> TTL.toMillis() + 1_000L);
        ObjectMapper mapper = new ObjectMapper();
        RouteSnapshot stale = route("u1", "old-device", 1L);
        stale.setSessionId("session-old");
        RouteSnapshot active = route("u1", "active-device", TTL.toMillis() + 999L);
        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("route:old-device", mapper.writeValueAsString(stale));
        entries.put("heartbeat:old-device", "1");
        entries.put("route:active-device", mapper.writeValueAsString(active));
        entries.put("heartbeat:active-device", String.valueOf(TTL.toMillis() + 999L));
        when(hashOps.entries(RedisKeys.onlineUser("u1"))).thenReturn(entries);
        when(hashOps.get(RedisKeys.onlineUser("u1"), "route:old-device"))
                .thenReturn(mapper.writeValueAsString(stale));
        when(redisTemplate.execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineUser("u1"))),
                eq("old-device"),
                eq(String.valueOf(TTL.toSeconds())),
                eq(""))).thenReturn(1L);

        List<RouteSnapshot> result = service.findByUser("u1");

        assertEquals(List.of("active-device"), result.stream().map(RouteSnapshot::getDeviceId).toList());
        verify(redisTemplate).execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineUser("u1"))),
                eq("old-device"),
                eq(String.valueOf(TTL.toSeconds())),
                eq(""));
        verify(redisTemplate).execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineSession("session-old"))),
                eq("u1:old-device"),
                eq(""));
        verify(hashOps, never()).delete(
                RedisKeys.onlineUser("u1"), "route:active-device", "heartbeat:active-device");
    }

    @Test
    @SuppressWarnings("unchecked")
    void refreshBatchShouldUseEvalShaAcrossClusterWithoutPipelineAndRefreshOnlyAcceptedSessions() throws Exception {
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        RedisFuture<Object> accepted = mock(RedisFuture.class);
        RedisFuture<Object> rejected = mock(RedisFuture.class);
        when(accepted.get(anyLong(), any(TimeUnit.class))).thenReturn(1L);
        when(rejected.get(anyLong(), any(TimeUnit.class))).thenReturn(0L);
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(async.evalsha(any(String.class), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class)))
                .thenReturn(accepted, rejected, accepted);
        when(redisTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });

        service.refreshBatch(List.of(
                new RouteHeartbeat("u1", "ios-1", "c1", "s1", 1000L),
                new RouteHeartbeat("u2", "ios-2", "c2", "s2", 1000L)));

        verify(clusterConn, never()).openPipeline();
        verify(async, times(3)).evalsha(any(String.class), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void findByUsersShouldBatchReadClusterHashesWithoutPipeline() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        RedisFuture<Map<byte[], byte[]>> u1Future = mock(RedisFuture.class);
        RedisFuture<Map<byte[], byte[]>> u2Future = mock(RedisFuture.class);
        RouteSnapshot u1Route = route("u1", "ios-1", 999_999L);
        u1Route.setGatewayNode("gw-1");
        Map<byte[], byte[]> u1Hash = new LinkedHashMap<>();
        u1Hash.put("route:ios-1".getBytes(StandardCharsets.UTF_8),
                mapper.writeValueAsString(u1Route).getBytes(StandardCharsets.UTF_8));
        u1Hash.put("heartbeat:ios-1".getBytes(StandardCharsets.UTF_8),
                "999999".getBytes(StandardCharsets.UTF_8));
        when(u1Future.get(anyLong(), any(TimeUnit.class))).thenReturn(u1Hash);
        when(u2Future.get(anyLong(), any(TimeUnit.class))).thenReturn(Map.of());
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(async.hgetall(any(byte[].class))).thenReturn(u1Future, u2Future);
        when(redisTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });

        Map<String, List<RouteSnapshot>> routes = service.findByUsers(List.of("u1", "u2", "u1"));

        verify(clusterConn, never()).openPipeline();
        verify(async, times(2)).hgetall(any(byte[].class));
        assertEquals(1, routes.get("u1").size());
        assertEquals("gw-1", routes.get("u1").get(0).getGatewayNode());
        assertTrue(routes.get("u2").isEmpty());
    }

    @Test
    void unregisterWithSessionShouldSkipHgetAndDeleteUserAndSessionWhenMatched() {
        when(redisTemplate.execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineUser("u1"))),
                eq("ios-1"),
                eq(String.valueOf(TTL.toSeconds())),
                eq("conn-1"))).thenReturn(1L);

        service.unregister("u1", "ios-1", "sess-1", "conn-1");

        verifyNoInteractions(hashOps);
        verify(redisTemplate).execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineUser("u1"))),
                eq("ios-1"),
                eq(String.valueOf(TTL.toSeconds())),
                eq("conn-1"));
        verify(redisTemplate).execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineSession("sess-1"))),
                eq("u1:ios-1"),
                eq("conn-1"));
    }

    @Test
    void unregisterWithSessionShouldSkipSessionDeleteWhenUserFencingReturnsZero() {
        when(redisTemplate.execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineUser("u1"))),
                eq("ios-1"),
                eq(String.valueOf(TTL.toSeconds())),
                eq("conn-old"))).thenReturn(0L);

        service.unregister("u1", "ios-1", "sess-1", "conn-old");

        verifyNoInteractions(hashOps);
        verify(redisTemplate, never()).execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineSession("sess-1"))),
                any(),
                any());
    }

    @Test
    void unregisterWithSessionShouldSkipSessionDeleteWhenSessionIdBlank() {
        when(redisTemplate.execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineUser("u1"))),
                eq("ios-1"),
                eq(String.valueOf(TTL.toSeconds())),
                eq("conn-1"))).thenReturn(1L);

        service.unregister("u1", "ios-1", "   ", "conn-1");

        verifyNoInteractions(hashOps);
        verify(redisTemplate).execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineUser("u1"))),
                eq("ios-1"),
                eq(String.valueOf(TTL.toSeconds())),
                eq("conn-1"));
        verify(redisTemplate, never()).execute(anyLongScript(), anyList(), any(), any());
    }

    @Test
    void unregisterWithBlankConnectionIdShouldFallbackSafelyWithoutDeletingMismatchedSession() throws Exception {
        RouteSnapshot active = new RouteSnapshot();
        active.setUserId("u1");
        active.setDeviceId("ios-1");
        active.setSessionId("sess-1");
        active.setConnectionId("conn-live");
        when(hashOps.get(RedisKeys.onlineUser("u1"), "route:ios-1"))
                .thenReturn(new ObjectMapper().writeValueAsString(active));
        when(redisTemplate.execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineUser("u1"))),
                eq("ios-1"),
                eq(String.valueOf(TTL.toSeconds())),
                eq(" "))).thenReturn(0L);

        service.unregister("u1", "ios-1", "sess-1", " ");

        verify(redisTemplate, never()).execute(
                anyLongScript(),
                eq(List.of(RedisKeys.onlineSession("sess-1"))),
                any(),
                any());
    }

    @Test
    void unregisterWithBlankUserOrDeviceShouldNoOp() {
        service.unregister(" ", "ios-1", "sess-1", "conn-1");
        service.unregister("u1", "", "sess-1", "conn-1");

        verifyNoInteractions(hashOps);
        verify(redisTemplate, never()).execute(anyLongScript(), anyList(), any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void unregisterBatchShouldFilterInvalidAndRunPhase2OnlyForPhase1MatchedItems() throws Exception {
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        RedisFuture<Object> removed = mock(RedisFuture.class);
        RedisFuture<Object> skipped = mock(RedisFuture.class);
        when(removed.get(anyLong(), any(TimeUnit.class))).thenReturn(1L);
        when(skipped.get(anyLong(), any(TimeUnit.class))).thenReturn(0L);
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(async.evalsha(any(String.class), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class)))
                .thenReturn(removed, skipped, removed, removed);
        when(redisTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });

        service.unregisterBatch(Arrays.asList(
                null,
                new RouteUnregister(null, "ios-0", "sess-0", "conn-0"),
                new RouteUnregister(" ", "ios-0", "sess-0", "conn-0"),
                new RouteUnregister("u0", " ", "sess-0", "conn-0"),
                new RouteUnregister("u0", "ios-0", "sess-0", null),
                new RouteUnregister("u0", "ios-0", "sess-0", "   "),
                new RouteUnregister("u1", "ios-1", "sess-1", "conn-1"),
                new RouteUnregister("u2", "ios-2", "sess-2", "conn-old"),
                new RouteUnregister("u3", "ios-3", "", "conn-3")));

        verifyNoInteractions(hashOps);
        verify(clusterConn, never()).openPipeline();
        verify(redisTemplate, times(2)).execute(any(RedisCallback.class));

        ArgumentCaptor<byte[][]> keysCaptor = ArgumentCaptor.forClass(byte[][].class);
        ArgumentCaptor<byte[][]> argsCaptor = ArgumentCaptor.forClass(byte[][].class);
        verify(async, times(4)).evalsha(
                any(String.class), eq(ScriptOutputType.INTEGER), keysCaptor.capture(), argsCaptor.capture());

        List<byte[][]> allKeys = keysCaptor.getAllValues();
        List<byte[][]> allArgs = argsCaptor.getAllValues();
        assertEquals(RedisKeys.onlineUser("u1"), new String(allKeys.get(0)[0], StandardCharsets.UTF_8));
        assertEquals("conn-1", new String(allArgs.get(0)[2], StandardCharsets.UTF_8));
        assertEquals(RedisKeys.onlineUser("u2"), new String(allKeys.get(1)[0], StandardCharsets.UTF_8));
        assertEquals(RedisKeys.onlineUser("u3"), new String(allKeys.get(2)[0], StandardCharsets.UTF_8));
        assertEquals(RedisKeys.onlineSession("sess-1"), new String(allKeys.get(3)[0], StandardCharsets.UTF_8));
        assertEquals("u1:ios-1", new String(allArgs.get(3)[0], StandardCharsets.UTF_8));
        assertEquals("conn-1", new String(allArgs.get(3)[1], StandardCharsets.UTF_8));
    }

    @Test
    @SuppressWarnings("unchecked")
    void unregisterBatchShouldSkipPhase2WhenAllPhase1ReturnZero() throws Exception {
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        RedisFuture<Object> skipped = mock(RedisFuture.class);
        when(skipped.get(anyLong(), any(TimeUnit.class))).thenReturn(0L);
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(async.evalsha(any(String.class), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class)))
                .thenReturn(skipped);
        when(redisTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });

        service.unregisterBatch(List.of(
                new RouteUnregister("u1", "ios-1", "sess-1", "conn-old-1"),
                new RouteUnregister("u2", "ios-2", "sess-2", "conn-old-2")));

        verifyNoInteractions(hashOps);
        verify(redisTemplate, times(1)).execute(any(RedisCallback.class));
        verify(async, times(2)).evalsha(
                any(String.class), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void unregisterBatchShouldSplitIntoChunksOfAtMost500() throws Exception {
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        RedisFuture<Object> removed = mock(RedisFuture.class);
        RedisFuture<Object> skipped = mock(RedisFuture.class);
        when(removed.get(anyLong(), any(TimeUnit.class))).thenReturn(1L);
        when(skipped.get(anyLong(), any(TimeUnit.class))).thenReturn(0L);
        when(clusterConn.getNativeConnection()).thenReturn(async);

        AtomicInteger callbackSeq = new AtomicInteger();
        AtomicInteger currentBatchCalls = new AtomicInteger();
        List<Integer> batchSizes = new ArrayList<>();
        when(async.evalsha(any(String.class), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class)))
                .thenAnswer(inv -> {
                    currentBatchCalls.incrementAndGet();
                    return callbackSeq.get() == 3 ? skipped : removed;
                });
        when(redisTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            callbackSeq.incrementAndGet();
            currentBatchCalls.set(0);
            RedisCallback<?> callback = inv.getArgument(0);
            Object result = callback.doInRedis(clusterConn);
            batchSizes.add(currentBatchCalls.get());
            return result;
        });

        List<RouteUnregister> items = new ArrayList<>(1_050);
        for (int i = 0; i < 1_050; i++) {
            items.add(new RouteUnregister("u" + i, "dev-" + i, "sess-" + i, "conn-" + i));
        }

        service.unregisterBatch(items);

        verifyNoInteractions(hashOps);
        verify(clusterConn, never()).openPipeline();
        assertEquals(List.of(500, 500, 500, 50, 50), batchSizes);
    }

    @Test
    void unregisterBatchShouldNoOpWhenEmptyOrAllEntriesInvalid() {
        service.unregisterBatch(null);
        service.unregisterBatch(List.of());
        service.unregisterBatch(Arrays.asList(
                null,
                new RouteUnregister("u1", "ios-1", "sess-1", null),
                new RouteUnregister("u1", "ios-1", "sess-1", " ")));

        verifyNoInteractions(hashOps);
        verify(redisTemplate, never()).execute(any(RedisCallback.class));
    }

    private static RedisScript<Long> anyLongScript() {
        return any();
    }

    private static RouteSnapshot route(String userId, String deviceId, long heartbeatAt) {
        RouteSnapshot snapshot = new RouteSnapshot();
        snapshot.setUserId(userId);
        snapshot.setDeviceId(deviceId);
        snapshot.setHeartbeatAt(heartbeatAt);
        return snapshot;
    }
}
