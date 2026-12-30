package com.cheeseocean.im.infra.ops.netty;

import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.ops.OpsConnectionSummaryProvider;
import com.cheeseocean.im.common.core.ops.OpsDiagnosticsProvider;
import com.cheeseocean.im.common.core.queue.QueueListenerControl;
import com.cheeseocean.im.common.ops.OpsAgentHeaders;
import com.cheeseocean.im.infra.ops.LifecycleController;
import com.cheeseocean.im.infra.ops.OpsAgentService;
import com.cheeseocean.im.infra.ops.OpsLogLevelManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.info.InfoEndpoint;
import org.springframework.boot.availability.ApplicationAvailabilityBean;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroup;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;
import org.springframework.boot.health.actuate.endpoint.HttpCodeStatusMapper;
import org.springframework.boot.health.actuate.endpoint.StatusAggregator;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthContributor;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.registry.DefaultHealthContributorRegistry;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggerConfiguration;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mock.env.MockEnvironment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证非 Web 服务使用的 Netty 运维管理 HTTP 服务器完整暴露 {@code /ops/**} 与 {@code /actuator/**} 端点。
 *
 * @author xxxcrel
 */
class NettyOpsManagementServerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    private NettyOpsManagementServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void servesActuatorAndOpsEndpointsOverNettyWithoutServletContainer() throws Exception {
        NodeIdentityProvider identityProvider = new NodeIdentityProvider(
                "po-node-1", "cheese-im-postoffice", "cluster-a", "1.0.0", "abc1234", "", "standalone");

        ApplicationAvailabilityBean availability = new ApplicationAvailabilityBean();
        availability.onApplicationEvent(new AvailabilityChangeEvent<>(this, LivenessState.CORRECT));
        availability.onApplicationEvent(new AvailabilityChangeEvent<>(this, ReadinessState.ACCEPTING_TRAFFIC));

        LoggingSystem loggingSystem = mock(LoggingSystem.class);
        when(loggingSystem.getLoggerConfiguration("com.cheeseocean.im.postoffice"))
                .thenReturn(new LoggerConfiguration("com.cheeseocean.im.postoffice", LogLevel.INFO, LogLevel.INFO));
        OpsLogLevelManager logLevelManager = new OpsLogLevelManager(loggingSystem, identityProvider.getNodeId());

        AtomicBoolean paused = new AtomicBoolean(false);
        QueueListenerControl queueControl = new QueueListenerControl() {
            @Override
            public List<ListenerSnapshot> list() {
                return List.of(new ListenerSnapshot(
                        "postmaster-ingress", "ingress", "kafka", true, paused.get(), 0));
            }

            @Override
            public ListenerSnapshot pause(String listenerId) {
                if (!"postmaster-ingress".equals(listenerId)) {
                    throw new IllegalArgumentException("unknown listener: " + listenerId);
                }
                paused.set(true);
                return list().getFirst();
            }

            @Override
            public ListenerSnapshot resume(String listenerId) {
                if (!"postmaster-ingress".equals(listenerId)) {
                    throw new IllegalArgumentException("unknown listener: " + listenerId);
                }
                paused.set(false);
                return list().getFirst();
            }

            @Override
            public void pauseAll() {
                paused.set(true);
            }

            @Override
            public boolean awaitAllInFlight(Duration timeout) {
                return true;
            }

            @Override
            public void stopAll() {
                paused.set(true);
            }
        };

        ApplicationEventPublisher publisher = event -> {
            if (event instanceof AvailabilityChangeEvent<?> changeEvent) {
                availability.onApplicationEvent(changeEvent);
            }
        };
        LifecycleController lifecycleController = new LifecycleController(
                identityProvider,
                publisher,
                providerOf(queueControl),
                emptyProvider());
        lifecycleController.start();

        OpsConnectionSummaryProvider connSummaryProvider = () ->
                new OpsConnectionSummaryProvider.ConnectionSummarySnapshot(
                        12, 9, Map.of("IOS", 7L, "WEB", 5L), Map.of("TCP", 10L, "WS", 2L));
        OpsDiagnosticsProvider diagnosticsProvider = new OpsDiagnosticsProvider() {
            @Override
            public Map<String, Object> diagnoseUser(String userId) {
                return Map.of("userId", userId, "online", true);
            }

            @Override
            public Map<String, Object> diagnoseConversation(String conversationId) {
                return Map.of("conversationId", conversationId);
            }

            @Override
            public Map<String, Object> diagnoseMessage(String msgId) {
                return Map.of("msgId", msgId);
            }
        };

        MockEnvironment env = new MockEnvironment()
                .withProperty("server.port", "-1")
                .withProperty("management.server.address", "127.0.0.1")
                .withProperty("management.server.port", "0")
                .withProperty("cheeseim.postoffice.tcp.port", "5148")
                .withProperty("dubbo.protocol.port", "20880");

        OpsAgentService opsAgentService = new OpsAgentService(
                identityProvider,
                logLevelManager,
                providerOf(lifecycleController),
                providerOf(queueControl),
                providerOf(availability),
                providerOf(connSummaryProvider),
                emptyProvider(),
                emptyProvider(),
                providerOf(diagnosticsProvider),
                emptyProvider(),
                env);

        HealthContributor livenessIndicator = (HealthIndicator) () ->
                availability.getLivenessState() == LivenessState.CORRECT
                        ? Health.up().build()
                        : Health.down().build();
        HealthContributor readinessIndicator = (HealthIndicator) () ->
                availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC
                        ? Health.up().build()
                        : Health.outOfService().build();
        DefaultHealthContributorRegistry registry = new DefaultHealthContributorRegistry();
        registry.registerContributor("livenessState", livenessIndicator);
        registry.registerContributor("readinessState", readinessIndicator);

        HealthEndpointGroup primaryGroup = simpleGroup(Set.of("livenessState", "readinessState"));
        HealthEndpointGroup livenessGroup = simpleGroup(Set.of("livenessState"));
        HealthEndpointGroup readinessGroup = simpleGroup(Set.of("readinessState"));
        HealthEndpointGroups groups = HealthEndpointGroups.of(
                primaryGroup, Map.of("liveness", livenessGroup, "readiness", readinessGroup));
        HealthEndpoint healthEndpoint = new HealthEndpoint(registry, null, groups, null);

        InfoEndpoint infoEndpoint = new InfoEndpoint(List.of(builder -> builder.withDetail("app", "postoffice")));

        PrometheusMeterRegistry promRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        promRegistry.counter("cheeseim_test_messages_total").increment();
        OpsPrometheusScraper scraper = (accept, includedNames) -> new OpsPrometheusScraper.ScrapeResult(
                200,
                "text/plain; version=0.0.4; charset=utf-8",
                promRegistry.scrape().getBytes(StandardCharsets.UTF_8));

        ExecutorService executor = NettyOpsManagementServer.newDispatchExecutor();
        NettyOpsHttpHandler handler = new NettyOpsHttpHandler(
                opsAgentService,
                objectMapper,
                providerOf(healthEndpoint),
                providerOf(groups),
                providerOf(infoEndpoint),
                providerOf(scraper),
                executor);
        server = new NettyOpsManagementServer(env, handler, executor);
        server.start();

        assertTrue(server.isRunning());
        assertTrue(server.getBoundPort() > 0);
        assertTrue(NettyOpsManagementServer.LIFECYCLE_PHASE < LifecycleController.LIFECYCLE_PHASE);

        String baseUrl = "http://127.0.0.1:" + server.getBoundPort();

        // 1. Actuator health / liveness / readiness / info / prometheus
        HttpResponse<String> healthResp = get(baseUrl + "/actuator/health");
        assertEquals(200, healthResp.statusCode());
        assertEquals("UP", objectMapper.readTree(healthResp.body()).path("status").asText());

        HttpResponse<String> readinessResp = get(baseUrl + "/actuator/health/readiness");
        assertEquals(200, readinessResp.statusCode());
        assertEquals("UP", objectMapper.readTree(readinessResp.body()).path("status").asText());

        HttpResponse<String> infoResp = get(baseUrl + "/actuator/info");
        assertEquals(200, infoResp.statusCode());
        assertEquals("postoffice", objectMapper.readTree(infoResp.body()).path("app").asText());

        HttpResponse<String> promResp = get(baseUrl + "/actuator/prometheus");
        assertEquals(200, promResp.statusCode());
        assertTrue(promResp.body().contains("cheeseim_test_messages_total"));

        // 2. /ops/node & /ops/connections/summary
        HttpResponse<String> nodeResp = get(baseUrl + "/ops/node");
        assertEquals(200, nodeResp.statusCode());
        JsonNode nodeJson = objectMapper.readTree(nodeResp.body());
        assertEquals("po-node-1", nodeJson.path("nodeId").asText());
        assertEquals("SERVING", nodeJson.path("lifecycleState").asText());
        assertEquals(12, nodeJson.path("activeConnections").asInt());

        HttpResponse<String> connResp = get(baseUrl + "/ops/connections/summary");
        assertEquals(200, connResp.statusCode());
        assertEquals(9, objectMapper.readTree(connResp.body()).path("onlineUsers").asInt());

        // 3. /ops/queue/listeners & state toggle
        HttpResponse<String> listenersResp = get(baseUrl + "/ops/queue/listeners");
        assertEquals(200, listenersResp.statusCode());
        assertEquals("postmaster-ingress", objectMapper.readTree(listenersResp.body()).get(0).path("listenerId").asText());

        HttpResponse<String> pauseResp = put(
                baseUrl + "/ops/queue/listeners/postmaster-ingress/state",
                "{\"paused\":true,\"reason\":\"ops-test\"}",
                "tester");
        assertEquals(200, pauseResp.statusCode());
        assertTrue(objectMapper.readTree(pauseResp.body()).path("paused").asBoolean());

        HttpResponse<String> missingListenerResp = put(
                baseUrl + "/ops/queue/listeners/not-exist/state",
                "{\"paused\":true}",
                "tester");
        assertEquals(404, missingListenerResp.statusCode());

        // 4. /ops/log-level (valid + invalid)
        HttpResponse<String> logResp = put(
                baseUrl + "/ops/log-level",
                "{\"loggerName\":\"com.cheeseocean.im.postoffice\",\"level\":\"DEBUG\",\"ttlSeconds\":120}",
                "alice");
        assertEquals(200, logResp.statusCode());
        assertEquals("DEBUG", objectMapper.readTree(logResp.body()).path("appliedLevel").asText());

        HttpResponse<String> badLogResp = put(
                baseUrl + "/ops/log-level",
                "{\"loggerName\":\"\",\"level\":\"DEBUG\",\"ttlSeconds\":10}",
                "alice");
        assertEquals(400, badLogResp.statusCode());

        // 5. /ops/diagnostics with URL-encoded conversationId
        HttpResponse<String> diagResp = get(baseUrl + "/ops/diagnostics/conversation/s%3Au1%3Au2");
        assertEquals(200, diagResp.statusCode());
        assertEquals("s:u1:u2", objectMapper.readTree(diagResp.body()).path("conversationId").asText());

        // 6. /ops/lifecycle DRAINING transitions readiness probe to 503 while liveness remains 200
        HttpResponse<String> drainResp = put(
                baseUrl + "/ops/lifecycle",
                "{\"targetState\":\"DRAINING\",\"deadlineSeconds\":10,\"reason\":\"maintenance\"}",
                "ops-admin");
        assertEquals(200, drainResp.statusCode());
        assertEquals("DRAINING", objectMapper.readTree(drainResp.body()).path("lifecycleState").asText());

        HttpResponse<String> readinessDown = get(baseUrl + "/actuator/health/readiness");
        assertEquals(503, readinessDown.statusCode());
        HttpResponse<String> livenessStillUp = get(baseUrl + "/actuator/health/liveness");
        assertEquals(200, livenessStillUp.statusCode());

        // 7. Unknown path -> 404, wrong method -> 405
        assertEquals(404, get(baseUrl + "/ops/does-not-exist").statusCode());
        assertEquals(405, put(baseUrl + "/ops/node", "{}", "dev").statusCode());
    }

    private HttpResponse<String> get(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).GET().build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> put(String url, String json, String operator) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .header(OpsAgentHeaders.OPERATOR, operator)
                .PUT(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static HealthEndpointGroup simpleGroup(Set<String> members) {
        return new HealthEndpointGroup() {
            @Override
            public boolean isMember(String name) {
                return members.contains(name);
            }

            @Override
            public boolean showComponents(org.springframework.boot.actuate.endpoint.SecurityContext securityContext) {
                return false;
            }

            @Override
            public boolean showDetails(org.springframework.boot.actuate.endpoint.SecurityContext securityContext) {
                return false;
            }

            @Override
            public StatusAggregator getStatusAggregator() {
                return StatusAggregator.getDefault();
            }

            @Override
            public HttpCodeStatusMapper getHttpCodeStatusMapper() {
                return HttpCodeStatusMapper.getDefault();
            }

            @Override
            public org.springframework.boot.health.actuate.endpoint.AdditionalHealthEndpointPath getAdditionalPath() {
                return null;
            }
        };
    }

    private static <T> ObjectProvider<T> providerOf(T instance) {
        return new ObjectProvider<>() {
            @Override
            public T getObject() {
                return instance;
            }

            @Override
            public T getObject(Object... args) {
                return instance;
            }

            @Override
            public T getIfAvailable() {
                return instance;
            }

            @Override
            public T getIfUnique() {
                return instance;
            }

            @Override
            public Iterator<T> iterator() {
                return List.of(instance).iterator();
            }

            @Override
            public Stream<T> stream() {
                return Stream.of(instance);
            }
        };
    }

    private static <T> ObjectProvider<T> emptyProvider() {
        return new ObjectProvider<>() {
            @Override
            public T getObject() {
                throw new IllegalStateException("No bean available");
            }

            @Override
            public T getObject(Object... args) {
                throw new IllegalStateException("No bean available");
            }

            @Override
            public T getIfAvailable() {
                return null;
            }

            @Override
            public T getIfUnique() {
                return null;
            }

            @Override
            public Iterator<T> iterator() {
                return List.<T>of().iterator();
            }

            @Override
            public Stream<T> stream() {
                return Stream.empty();
            }
        };
    }
}
