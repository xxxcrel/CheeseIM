package com.cheeseocean.im.authcenter.session;

import com.cheeseocean.im.authcenter.auth.AccessTokenService;
import com.cheeseocean.im.authcenter.auth.JwtTokenIssuer;
import com.cheeseocean.im.authcenter.config.AuthCenterConfig;
import com.cheeseocean.im.authcenter.identity.LoginIdentityVerifier;
import com.cheeseocean.im.authcenter.identity.VerifiedLoginIdentity;
import com.cheeseocean.im.authcenter.repository.RefreshTokenRepository;
import com.cheeseocean.im.authcenter.repository.SessionRepository;
import com.cheeseocean.im.authcenter.repository.UserSecurityRepository;
import com.cheeseocean.im.common.api.auth.AuthenticationCommand;
import com.cheeseocean.im.common.api.auth.AuthenticationResult;
import com.cheeseocean.im.common.api.connection.KickoffCommandService;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.enums.SessionStatus;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.core.business.repository.UserSecurityStateRepository;
import com.cheeseocean.im.common.core.store.rocksdb.RocksDbSupport;
import com.cheeseocean.im.common.core.store.session.SessionStateStore;
import com.cheeseocean.im.common.core.store.session.refresh.rocksdb.RocksDbRefreshTokenStateStore;
import com.cheeseocean.im.common.core.store.session.rocksdb.RocksDbSessionStateStore;
import com.cheeseocean.im.common.core.store.session.rocksdb.RocksDbUserSecurityStateStore;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * R14 验收回归：验证同设备多登录全凭证撤销、并发 login/revoke 代际边界、其他设备隔离与存量无代际会话兼容。
 */
class DeviceSessionRevocationConcurrencyTest {

    @Test
    void kickoffDeviceShouldRevokeAllOldCredentialsOnDeviceWithoutAffectingOtherDevices() throws Exception {
        Fixture fixture = createFixture(null);

        AuthenticationResult phone1 = fixture.lifecycle.login(loginCommand("u1", "phone"));
        AuthenticationResult phone2 = fixture.lifecycle.login(loginCommand("u1", "phone"));
        AuthenticationResult tablet = fixture.lifecycle.login(loginCommand("u1", "tablet"));

        fixture.lifecycle.kickoffDevice("u1", "phone");

        // 同设备两次登录的 access token、session、refresh family、WS ticket 全部拒绝。
        assertThat(fixture.query.isSessionValid(phone1.getSessionId())).isFalse();
        assertThat(fixture.query.isSessionValid(phone2.getSessionId())).isFalse();
        assertThatThrownBy(() -> fixture.query.getByAccessToken(phone1.getAccessToken()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> fixture.query.getByAccessToken(phone2.getAccessToken()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> fixture.lifecycle.refresh(phone1.getRefreshToken()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> fixture.lifecycle.refresh(phone2.getRefreshToken()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> fixture.issue.issueWsTicket(phone1.getAccessToken(), "phone", "ios", "1.0"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> fixture.issue.issueWsTicket(phone2.getAccessToken(), "phone", "ios", "1.0"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(fixture.kickedSessions).containsExactlyInAnyOrder(phone1.getSessionId(), phone2.getSessionId());

        // 其他设备完全不受影响。
        assertThat(fixture.query.isSessionValid(tablet.getSessionId())).isTrue();
        assertThat(fixture.query.getByAccessToken(tablet.getAccessToken()).getSessionId())
                .isEqualTo(tablet.getSessionId());
        AuthenticationResult refreshedTablet = fixture.lifecycle.refresh(tablet.getRefreshToken());
        assertThat(refreshedTablet.getSessionId()).isEqualTo(tablet.getSessionId());
    }

    @Test
    void loginStartedBeforeConcurrentDeviceRevokeMustBeFencedAndRejected() throws Exception {
        CountDownLatch loginAboutToSave = new CountDownLatch(1);
        CountDownLatch allowLoginSave = new CountDownLatch(1);
        AtomicBoolean pauseOnce = new AtomicBoolean(true);

        Fixture fixture = createFixture(delegate -> new DelegatingSessionStateStore(delegate) {
            @Override
            public boolean saveForDeviceGeneration(SessionPrincipal session, long expectedGeneration, long ttlMs) {
                if ("phone".equals(session.getDeviceId()) && pauseOnce.compareAndSet(true, false)) {
                    loginAboutToSave.countDown();
                    try {
                        assertThat(allowLoginSave.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
                return super.saveForDeviceGeneration(session, expectedGeneration, ttlMs);
            }
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<AuthenticationResult> racingLogin = pool.submit(
                    () -> fixture.lifecycle.login(loginCommand("u1", "phone")));
            assertThat(loginAboutToSave.await(5, TimeUnit.SECONDS)).isTrue();

            fixture.lifecycle.kickoffDevice("u1", "phone");
            allowLoginSave.countDown();

            assertThatThrownBy(() -> racingLogin.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(BusinessException.class)
                    .hasRootCauseMessage(ErrorCode.AUTHENTICATION_FAILED.getDesc());

            // 竞态中被拦截的登录不能留下任何有效会话。
            for (SessionPrincipal stored : fixture.sessionRepository.findByUserId("u1")) {
                assertThat(fixture.query.isSessionValid(stored.getSessionId())).isFalse();
            }

            // revoke 完成后的新登录应拿到新代际并正常生效。
            AuthenticationResult freshLogin = fixture.lifecycle.login(loginCommand("u1", "phone"));
            assertThat(fixture.query.isSessionValid(freshLogin.getSessionId())).isTrue();
            assertThat(fixture.query.getByAccessToken(freshLogin.getAccessToken()).getDeviceGeneration())
                    .isEqualTo(1L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void loginStartedAfterGenerationAdvanceMustSurviveInFlightDeviceRevoke() throws Exception {
        CountDownLatch revokeAdvancedGen = new CountDownLatch(1);
        CountDownLatch allowRevokeContinue = new CountDownLatch(1);

        Fixture fixture = createFixture(delegate -> new DelegatingSessionStateStore(delegate) {
            @Override
            public DeviceRevocationSnapshot advanceDeviceGeneration(
                    String userId, String deviceId, long generationTtlMs) {
                DeviceRevocationSnapshot snapshot = super.advanceDeviceGeneration(userId, deviceId, generationTtlMs);
                revokeAdvancedGen.countDown();
                try {
                    assertThat(allowRevokeContinue.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return snapshot;
            }
        });

        AuthenticationResult beforeRevoke = fixture.lifecycle.login(loginCommand("u1", "phone"));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> revokeFuture = pool.submit(() -> fixture.lifecycle.kickoffDevice("u1", "phone"));
            assertThat(revokeAdvancedGen.await(5, TimeUnit.SECONDS)).isTrue();

            // revoke 刚推进代际，新登录在此之后发生，拿到 generation=1。
            AuthenticationResult afterRevoke = fixture.lifecycle.login(loginCommand("u1", "phone"));
            allowRevokeContinue.countDown();
            revokeFuture.get(5, TimeUnit.SECONDS);

            assertThat(fixture.query.isSessionValid(beforeRevoke.getSessionId())).isFalse();
            assertThat(fixture.query.isSessionValid(afterRevoke.getSessionId())).isTrue();
            assertThat(fixture.query.getByAccessToken(afterRevoke.getAccessToken()).getSessionId())
                    .isEqualTo(afterRevoke.getSessionId());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void revokeDeviceShouldAlsoRevokeRollingUpgradeLegacySessionWithoutGeneration() throws Exception {
        Fixture fixture = createFixture(null);

        SessionPrincipal legacy = new SessionPrincipal();
        legacy.setSessionId("sess:legacy-1");
        legacy.setUserId("u1");
        legacy.setDeviceId("phone");
        legacy.setTokenVersion(1L);
        legacy.setStatus(SessionStatus.ACTIVE);
        legacy.setRefreshTokenExpireAt(System.currentTimeMillis() + 600_000L);
        // 模拟旧版本：deviceGeneration == null 且仅通过旧 save 写入。
        fixture.sessionRepository.save(legacy, 600_000L);

        assertThat(fixture.query.isSessionValid("sess:legacy-1")).isTrue();

        fixture.lifecycle.kickoffDevice("u1", "phone");

        assertThat(fixture.query.isSessionValid("sess:legacy-1")).isFalse();
        assertThat(fixture.sessionRepository.findBySessionId("sess:legacy-1").getStatus())
                .isEqualTo(SessionStatus.REVOKED);
    }

    private static AuthenticationCommand loginCommand(String userId, String deviceId) {
        AuthenticationCommand command = new AuthenticationCommand();
        command.setIdentityAssertion("assertion:" + userId);
        command.setDeviceId(deviceId);
        command.setPlatformId(PlatformType.IOS.getCode());
        command.setClientVersion("1.0.0");
        return command;
    }

    private Fixture createFixture(StoreWrapper wrapper) throws Exception {
        Path tempDir = Files.createTempDirectory("cheeseim-r14-test");
        var mapper = ObjectMapperFactory.createDefaultMapper();
        RocksDbSupport support = new RocksDbSupport(tempDir, mapper);

        AuthCenterConfig config = new AuthCenterConfig();
        config.getSecurity().setJwtSecret("0123456789abcdef0123456789abcdef");
        config.getSecurity().setTokenExpiration(3_600_000L);
        config.getRefreshToken().setTtlMs(86_400_000L);

        RocksDbSessionStateStore baseSessionStore = new RocksDbSessionStateStore(support);
        SessionStateStore sessionStore = wrapper == null ? baseSessionStore : wrapper.wrap(baseSessionStore);
        SessionRepository sessionRepository = new SessionRepository(sessionStore);
        RefreshTokenRepository refreshTokenRepository = new RefreshTokenRepository(
                new RocksDbRefreshTokenStateStore(tempDir.resolve("refresh"), mapper));

        UserSecurityStateRepository mongoSecurity = mock(UserSecurityStateRepository.class);
        UserSecurityState defaultState = new UserSecurityState();
        defaultState.setUserId("u1");
        defaultState.setTokenVersion(1L);
        defaultState.setBanned(false);
        when(mongoSecurity.findByUserId(anyString())).thenReturn(Optional.of(defaultState));

        UserSecurityRepository userSecurityRepository = new UserSecurityRepository(
                new RocksDbUserSecurityStateStore(support), mongoSecurity, config);

        JwtTokenIssuer jwtTokenIssuer = new JwtTokenIssuer(config);
        AccessTokenService accessTokenService = new AccessTokenService(config);
        SessionTicketService ticketService = new SessionTicketService(config, userSecurityRepository);

        List<String> kickedSessions = new ArrayList<>();
        SessionRevocationServiceImpl revocationService = new SessionRevocationServiceImpl(
                sessionRepository, userSecurityRepository, refreshTokenRepository, config);
        ReflectionTestUtils.setField(revocationService, "kickoffCommandService", new KickoffCommandService() {
            @Override
            public void kickoffBySession(KickoffCommand command) {
                kickedSessions.add(command.getSessionId());
            }

            @Override
            public void kickoffByUser(KickoffCommand command) {
            }

            @Override
            public void kickoffByDevice(KickoffCommand command) {
            }
        });

        LoginIdentityVerifier verifier = command -> new VerifiedLoginIdentity(
                command.getIdentityAssertion().substring("assertion:".length()));

        SessionLifecycleService lifecycle = new SessionLifecycleService(
                sessionRepository, refreshTokenRepository, userSecurityRepository,
                ticketService, jwtTokenIssuer, revocationService, config, verifier);
        SessionQueryServiceImpl query = new SessionQueryServiceImpl(
                sessionRepository, accessTokenService, ticketService, userSecurityRepository);
        SessionIssueServiceImpl issue = new SessionIssueServiceImpl(
                accessTokenService, ticketService, sessionRepository, userSecurityRepository);

        return new Fixture(sessionRepository, lifecycle, query, issue, kickedSessions);
    }

    @FunctionalInterface
    private interface StoreWrapper {
        SessionStateStore wrap(SessionStateStore delegate);
    }

    private record Fixture(
            SessionRepository sessionRepository,
            SessionLifecycleService lifecycle,
            SessionQueryServiceImpl query,
            SessionIssueServiceImpl issue,
            List<String> kickedSessions) {
    }

    private static class DelegatingSessionStateStore implements SessionStateStore {
        private final SessionStateStore delegate;

        DelegatingSessionStateStore(SessionStateStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public void save(SessionPrincipal session, long ttlMs) {
            delegate.save(session, ttlMs);
        }

        @Override
        public void save(SessionPrincipal session) {
            delegate.save(session);
        }

        @Override
        public void updateSession(SessionPrincipal session, long ttlMs) {
            delegate.updateSession(session, ttlMs);
        }

        @Override
        public SessionPrincipal findBySessionId(String sessionId) {
            return delegate.findBySessionId(sessionId);
        }

        @Override
        public List<SessionPrincipal> findByUserId(String userId) {
            return delegate.findByUserId(userId);
        }

        @Override
        public SessionPrincipal findByDevice(String userId, String deviceId) {
            return delegate.findByDevice(userId, deviceId);
        }

        @Override
        public void saveWsTicket(com.cheeseocean.im.common.api.dto.user.WsTicketPrincipal ticket, long ttlMs) {
            delegate.saveWsTicket(ticket, ttlMs);
        }

        @Override
        public com.cheeseocean.im.common.api.dto.user.WsTicketPrincipal findWsTicket(String ticket) {
            return delegate.findWsTicket(ticket);
        }

        @Override
        public com.cheeseocean.im.common.api.dto.user.WsTicketPrincipal consumeWsTicket(String ticket) {
            return delegate.consumeWsTicket(ticket);
        }

        @Override
        public long getDeviceGeneration(String userId, String deviceId) {
            return delegate.getDeviceGeneration(userId, deviceId);
        }

        @Override
        public boolean saveForDeviceGeneration(SessionPrincipal session, long expectedGeneration, long ttlMs) {
            return delegate.saveForDeviceGeneration(session, expectedGeneration, ttlMs);
        }

        @Override
        public DeviceRevocationSnapshot advanceDeviceGeneration(
                String userId, String deviceId, long generationTtlMs) {
            return delegate.advanceDeviceGeneration(userId, deviceId, generationTtlMs);
        }

        @Override
        public void removeDeviceSessionIndex(String userId, String deviceId, String sessionId) {
            delegate.removeDeviceSessionIndex(userId, deviceId, sessionId);
        }
    }
}
