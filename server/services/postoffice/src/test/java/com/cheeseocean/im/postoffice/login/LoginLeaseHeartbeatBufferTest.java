package com.cheeseocean.im.postoffice.login;

import com.cheeseocean.im.common.core.store.login.LoginLeaseRenewal;
import com.cheeseocean.im.common.core.store.login.LoginLeaseStore;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionContext;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link LoginLeaseHeartbeatBuffer} 的周期全量扫描已使用确定性抖动分散续租时间，
 * 避免 10 万连接在同一毫秒同时触发续租惊群。
 *
 * @author xxxcrel
 */
class LoginLeaseHeartbeatBufferTest {

    @Test
    @SuppressWarnings("unchecked")
    void stageFullRenewalShouldSpreadDueTimestampsAcrossHalfInterval() {
        LoginLeaseStore store = mock(LoginLeaseStore.class);
        ConnectionManager connectionManager = mock(ConnectionManager.class);
        ObjectProvider<LoginLeaseStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(store);

        ServerProperties properties = new ServerProperties();
        properties.getLoginLease().setEnforce(true);
        properties.getLoginLease().setRenewIntervalMs(60_000L);
        properties.getLoginLease().setTtlMs(180_000L);

        List<UserConnection> connections = new ArrayList<>(1_000);
        for (int i = 0; i < 1_000; i++) {
            UserConnection conn = new UserConnection();
            conn.setConnectionID("conn-lease-" + i);
            conn.setUserID("u-" + i);
            conn.setTenantId("default");
            conn.setLoginLeaseGeneration(1L);
            conn.setContext(new ConnectionContext());
            conn.setAuthenticated("ticket");
            connections.add(conn);
        }
        when(connectionManager.snapshotConnections()).thenReturn(connections);

        LoginLeaseHeartbeatBuffer buffer = new LoginLeaseHeartbeatBuffer(provider, connectionManager, properties);
        long triggerTime = System.currentTimeMillis() + 65_000L;
        buffer.stageFullRenewalIfDue(triggerTime);

        assertEquals(1_000, buffer.pendingCount());
        int dueAtStart = buffer.countDueAt(triggerTime);
        int dueAtQuarter = buffer.countDueAt(triggerTime + 15_000L);
        int dueAtEnd = buffer.countDueAt(triggerTime + 30_000L);

        assertTrue(dueAtStart < 50, "首毫秒到期数量应远小于总数，避免惊群: actual=" + dueAtStart);
        assertTrue(dueAtQuarter > 200 && dueAtQuarter < 800,
                "半窗口内应均匀分布: dueAtQuarter=" + dueAtQuarter);
        assertEquals(1_000, dueAtEnd, "全部连接必须在 renewInterval/2 窗口内排期完成");
    }

    @Test
    @SuppressWarnings("unchecked")
    void renewDueShouldChunkLargeBatchesAt500Items() {
        LoginLeaseStore store = mock(LoginLeaseStore.class);
        when(store.renewBatch(ArgumentMatchers.anyList())).thenReturn(Set.of());
        ConnectionManager connectionManager = mock(ConnectionManager.class);
        ObjectProvider<LoginLeaseStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(store);

        ServerProperties properties = new ServerProperties();
        properties.getLoginLease().setEnforce(true);
        properties.getLoginLease().setRenewIntervalMs(10_000L);
        properties.getLoginLease().setTtlMs(30_000L);
        properties.getLoginLease().setRenewBatchSize(2_000);

        List<UserConnection> connections = new ArrayList<>(1_200);
        for (int i = 0; i < 1_200; i++) {
            UserConnection conn = new UserConnection();
            conn.setConnectionID("conn-chunk-" + i);
            conn.setUserID("u-" + i);
            conn.setTenantId("default");
            conn.setLoginLeaseGeneration(1L);
            conn.setContext(new ConnectionContext());
            conn.setAuthenticated("ticket");
            connections.add(conn);
        }
        when(connectionManager.snapshotConnections()).thenReturn(connections);

        LoginLeaseHeartbeatBuffer buffer = new LoginLeaseHeartbeatBuffer(provider, connectionManager, properties);
        // 触发全量排期并在半周期窗口结束后刷新，验证 1200 条到期项按 500 分片分 3 次提交。
        long triggerTime = System.currentTimeMillis() + 15_000L;
        buffer.stageFullRenewalIfDue(triggerTime);
        buffer.renewDueAt(triggerTime + 10_000L);

        // 4 分片并行批刷时，每片均按 <=500 切分且总计续租全部 1200 条到期项。
        ArgumentCaptor<List<LoginLeaseRenewal>> captor =
                ArgumentCaptor.forClass(List.class);
        Mockito.verify(store, Mockito.atLeast(3)).renewBatch(captor.capture());
        int totalRenewed = 0;
        for (List<LoginLeaseRenewal> chunk : captor.getAllValues()) {
            assertTrue(chunk != null && !chunk.isEmpty() && chunk.size() <= 500);
            totalRenewed += chunk.size();
        }
        assertEquals(1_200, totalRenewed);
        assertEquals(0, buffer.pendingCount());
    }
}
