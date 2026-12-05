package com.cheeseocean.im.common.core.store.session.rocksdb;

import com.cheeseocean.im.common.api.dto.user.WsTicketPrincipal;
import com.cheeseocean.im.common.core.store.rocksdb.RocksDbSupport;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class RocksDbSessionStateStoreTest {

    @Test
    void consumeWsTicketShouldReturnOnceAndDeleteTicket() throws Exception {
        RocksDbSupport support = new RocksDbSupport(Files.createTempDirectory("cheeseim-ticket-test"),
                com.cheeseocean.im.common.core.util.ObjectMapperFactory.createDefaultMapper());
        RocksDbSessionStateStore store = new RocksDbSessionStateStore(support);
        WsTicketPrincipal ticket = new WsTicketPrincipal();
        ticket.setTicket("ticket-1");
        ticket.setExpireAt(System.currentTimeMillis() + 60_000L);

        store.saveWsTicket(ticket, Duration.ofMinutes(1).toMillis());

        WsTicketPrincipal consumed = store.consumeWsTicket("ticket-1");
        WsTicketPrincipal replay = store.consumeWsTicket("ticket-1");

        assertThat(consumed).isNotNull();
        assertThat(consumed.isUsed()).isTrue();
        assertThat(replay).isNull();
    }

    @Test
    void deviceGenerationShouldFenceStaleLoginAndCaptureAllDeviceSessions() throws Exception {
        RocksDbSupport support = new RocksDbSupport(Files.createTempDirectory("cheeseim-device-gen-test"),
                com.cheeseocean.im.common.core.util.ObjectMapperFactory.createDefaultMapper());
        RocksDbSessionStateStore store = new RocksDbSessionStateStore(support);

        com.cheeseocean.im.common.api.session.SessionPrincipal s1 = new com.cheeseocean.im.common.api.session.SessionPrincipal();
        s1.setSessionId("s1");
        s1.setUserId("u1");
        s1.setDeviceId("phone");
        com.cheeseocean.im.common.api.session.SessionPrincipal s2 = new com.cheeseocean.im.common.api.session.SessionPrincipal();
        s2.setSessionId("s2");
        s2.setUserId("u1");
        s2.setDeviceId("phone");
        com.cheeseocean.im.common.api.session.SessionPrincipal stale = new com.cheeseocean.im.common.api.session.SessionPrincipal();
        stale.setSessionId("s-stale");
        stale.setUserId("u1");
        stale.setDeviceId("phone");

        assertThat(store.saveForDeviceGeneration(s1, 0L, 60_000L)).isTrue();
        assertThat(store.saveForDeviceGeneration(s2, 0L, 60_000L)).isTrue();

        var snapshot = store.advanceDeviceGeneration("u1", "phone", 120_000L);
        assertThat(snapshot.generation()).isEqualTo(1L);
        assertThat(snapshot.sessionIds()).containsExactlyInAnyOrder("s1", "s2");
        assertThat(store.getDeviceGeneration("u1", "phone")).isEqualTo(1L);

        assertThat(store.saveForDeviceGeneration(stale, 0L, 60_000L)).isFalse();

        store.removeDeviceSessionIndex("u1", "phone", "s1");
        var secondSnapshot = store.advanceDeviceGeneration("u1", "phone", 120_000L);
        assertThat(secondSnapshot.generation()).isEqualTo(2L);
        assertThat(secondSnapshot.sessionIds()).containsExactly("s2");
    }
}
