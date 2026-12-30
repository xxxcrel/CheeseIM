package com.cheeseocean.im.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.encoder.Encoder;
import ch.qos.logback.core.status.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ansi.AnsiOutput;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.logging.LoggingInitializationContext;
import org.springframework.boot.logging.logback.LogbackLoggingSystem;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 校验四层配置结构（base / shared / modules / profiles）与各服务入口的解析结果及隔离不变量。
 *
 * @author xxxcrel
 */
class ConfigLayeringTest {

    private static final List<String> SERVICE_MODULES = List.of(
            "postdesk", "postbook", "postdepot", "postoffice", "postmaster", "postman"
    );

    private static final List<String> FORBIDDEN_MODULE_KEYS = List.of(
            "spring.application.name",
            "server.port",
            "management.server.port",
            "management.endpoint.health.group.readiness.include",
            "cheeseim.storage.enabled-domains",
            "cheeseim.queue.consumer.max-attempts",
            "cheeseim.queue.consumer.retry-interval-millis",
            "spring.mongodb.uri"
    );

    @Test
    void moduleFilesMustNotContainProcessExclusiveKeys() throws IOException {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        for (String module : SERVICE_MODULES) {
            String path = "modules/" + module + ".yml";
            List<PropertySource<?>> sources = loader.load(path, new ClassPathResource(path));
            assertThat(sources).as("module file %s should load", path).isNotEmpty();
            for (PropertySource<?> source : sources) {
                for (String forbiddenKey : FORBIDDEN_MODULE_KEYS) {
                    assertThat(source.containsProperty(forbiddenKey))
                            .as("module %s must not declare process-exclusive key %s", path, forbiddenKey)
                            .isFalse();
                }
            }
        }
    }

    @Test
    void clusterProfileMustNotContainLocalhostDefaults() throws IOException {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("profiles/cluster.yml", new ClassPathResource("profiles/cluster.yml"));
        assertThat(sources).hasSize(3);
        for (PropertySource<?> source : sources) {
            if (source instanceof EnumerablePropertySource<?> enumerable) {
                for (String key : enumerable.getPropertyNames()) {
                    String value = String.valueOf(enumerable.getProperty(key));
                    assertThat(value)
                            .as("profiles/cluster.yml property %s must not default to localhost", key)
                            .doesNotContain("localhost")
                            .doesNotContain("127.0.0.1");
                }
            }
        }
    }

    @Test
    void posthubShouldResolveCleanlyWithoutCrossModulePollution() {
        ConfigurableEnvironment env = loadEnvironment("application-posthub", List.of(), Map.of());

        assertThat(env.getProperty("spring.application.name")).isEqualTo("cheese-im-posthub");
        assertThat(env.getProperty("cheeseim.runtime.mode")).isEqualTo("standalone");
        assertThat(env.getProperty("server.port")).isEqualTo("18079");
        assertThat(env.getProperty("management.server.port")).isEqualTo("19079");
        assertThat(env.getProperty("management.endpoint.health.group.readiness.include"))
                .isEqualTo("readinessState,storage,redis");
        assertThat(env.getProperty("cheeseim.storage.type")).isEqualTo("postgres");
        assertThat(env.getProperty("cheeseim.storage.enabled-domains")).isEqualTo("business,history");
        assertThat(env.containsProperty("cheeseim.storage.postgres.history.url")).isTrue();
        assertThat(env.getProperty("cheeseim.queue.listeners.postmaster-history.concurrency")).isNull();
        assertThat(env.getProperty("cheeseim.conversation-seq.deployment-mode")).isNull();
        assertThat(env.getProperty("cheeseim.object-storage.enabled")).isEqualTo("true");
        assertThat(env.getProperty("cheeseim.object-storage.providers.primary.bucket")).isEqualTo("cheeseim-media");
        assertThat(env.getProperty("cheeseim.queue.type")).isEqualTo("chronicle");
        assertThat(env.getProperty("cheeseim.queue.consumer.retry-interval-millis")).isEqualTo("1000");
        assertThat(env.getProperty("cheeseim.postoffice.message-limits.max-default-bytes")).isEqualTo("32768");
        assertThat(env.getProperty("cheeseim.media.attachment-token.max-default-bytes")).isNull();
        assertThat(env.getProperty("cheeseim.auth.token.default-ttl-seconds")).isEqualTo("43200");
        assertThat(env.getProperty("cheeseim.auth.token.max-ttl-seconds")).isEqualTo("604800");
        assertThat(env.getProperty("cheeseim.auth.token.ttl-seconds")).isNull();
        assertThat(env.getProperty("dubbo.protocol.name")).isEqualTo("injvm");
        assertThat(env.getProperty("spring.data.redis.database")).isEqualTo("0");
        assertThat(env.getProperty("spring.data.redis.repositories.enabled")).isEqualTo("false");
        assertThat(env.getProperty("spring.jmx.enabled")).isEqualTo("false");
        assertThat(env.getProperty("spring.autoconfigure.exclude[0]"))
                .isEqualTo("org.springframework.boot.actuate.autoconfigure.web.server.ManagementContextAutoConfiguration");
    }

    @ParameterizedTest
    @CsvSource({
            "postdesk,   18079, 19079, none,             'readinessState,redis',         false, ''",
            "postbook,   -1,    19085, business,         'readinessState,storage,redis', true,  none",
            "postdepot,  -1,    19086, business,         'readinessState,storage,redis', true,  none",
            "postoffice, -1,    19080, none,             'readinessState,redis',         true,  none",
            "postmaster, -1,    19081, 'business,history','readinessState,storage,redis',true,  none",
            "postman,    -1,    19082, none,             'readinessState,redis',         true,  none"
    })
    void standardServicesShouldResolveExpectedProcessMetadata(
            String service,
            String expectedPort,
            String expectedManagementPort,
            String expectedDomains,
            String expectedReadiness,
            String expectedDubboRegister,
            String expectedWebType) {
        ConfigurableEnvironment env = loadEnvironment("application-" + service, List.of(), Map.of());

        assertThat(env.getProperty("spring.application.name")).isEqualTo("cheese-im-" + service);
        assertThat(env.getProperty("dubbo.application.name")).isEqualTo("cheese-im-" + service);
        assertThat(env.getProperty("cheeseim.runtime.mode")).isEqualTo("standard");
        assertThat(env.getProperty("dubbo.protocol.name")).isEqualTo("dubbo");
        assertThat(env.getProperty("dubbo.consumer.injvm")).isEqualTo("false");
        assertThat(env.getProperty("cheeseim.queue.type")).isNull();
        assertThat(env.getProperty("server.port")).isEqualTo(expectedPort);
        assertThat(env.getProperty("management.server.port")).isEqualTo(expectedManagementPort);
        if (!expectedWebType.isEmpty()) {
            assertThat(env.getProperty("spring.main.web-application-type")).isEqualTo(expectedWebType);
        }
        assertThat(env.getProperty("management.endpoint.health.group.readiness.include"))
                .isEqualTo(expectedReadiness);
        if (env.containsProperty("cheeseim.storage.enabled-domains")) {
            assertThat(env.getProperty("cheeseim.storage.enabled-domains")).isEqualTo(expectedDomains);
        }
        assertThat(env.getProperty("dubbo.registry.register")).isEqualTo(expectedDubboRegister);
        assertThat(env.getProperty("dubbo.registry.use-as-config-center")).isEqualTo("false");
        assertThat(env.getProperty("dubbo.config-center.address")).isNull();
        assertThat(env.getProperty("dubbo.metadata-report.address")).startsWith("consul://");
        assertThat(env.getProperty("spring.data.redis.database")).isEqualTo("0");
        assertThat(env.getProperty("spring.data.redis.repositories.enabled")).isEqualTo("false");
        assertThat(env.getProperty("spring.jmx.enabled")).isEqualTo("false");
        if ("postdesk".equals(service)) {
            assertThat(env.getProperty("spring.autoconfigure.exclude[0]"))
                    .isEqualTo("org.springframework.boot.actuate.autoconfigure.web.server.ManagementContextAutoConfiguration");
        }
    }

    @Test
    void clusterProfileShouldOverlayKafkaConsulAndPreserveServiceSpecificGuards() {
        Map<String, Object> clusterEnv = Map.of(
                "KAFKA_BOOTSTRAP_SERVERS", "kafka:9092",
                "CONSUL_SERVER_ADDR", "consul:8500"
        );

        ConfigurableEnvironment postdesk = loadEnvironment("application-postdesk", List.of("cluster"), clusterEnv);
        assertThat(postdesk.getProperty("cheeseim.runtime.mode")).isEqualTo("cluster");
        assertThat(postdesk.getProperty("dubbo.registry.register")).isEqualTo("false");
        assertThat(postdesk.getProperty("dubbo.registry.address")).isEqualTo("consul://consul:8500");
        assertThat(postdesk.getProperty("dubbo.registry.use-as-config-center")).isEqualTo("false");
        assertThat(postdesk.getProperty("dubbo.config-center.address")).isNull();
        assertThat(postdesk.getProperty("dubbo.metadata-report.address")).isEqualTo("consul-mapping://consul:8500");
        assertThat(postdesk.getProperty("cheeseim.api.rate-limit.trusted-proxy-hops")).isEqualTo("1");

        ConfigurableEnvironment postman = loadEnvironment("application-postman", List.of("cluster"), clusterEnv);
        assertThat(postman.getProperty("cheeseim.runtime.mode")).isEqualTo("cluster");
        assertThat(postman.getProperty("dubbo.protocol.name")).isEqualTo("dubbo");
        assertThat(postman.getProperty("cheeseim.queue.type")).isEqualTo("kafka");
        assertThat(postman.getProperty("cheeseim.queue.consumer.max-attempts")).isEqualTo("6");
        assertThat(postman.getProperty("cheeseim.queue.consumer.retry-interval-millis")).isEqualTo("4000");
        assertThat(postman.getProperty("cheeseim.queue.kafka.topics.topic-partitions.delivery")).isNull();
        assertThat(postman.getProperty("cheeseim.storage.enabled-domains")).isEqualTo("none");

        ConfigurableEnvironment postmaster = loadEnvironment("application-postmaster", List.of("cluster"), clusterEnv);
        assertThat(postmaster.getProperty("cheeseim.queue.consumer.retry-interval-millis")).isEqualTo("1000");
        assertThat(postmaster.getProperty("cheeseim.storage.enabled-domains")).isEqualTo("business,history");
        assertThat(postmaster.getProperty("cheeseim.storage.postgres.prepare-threshold")).isEqualTo("0");
        assertThat(postmaster.getProperty("cheeseim.queue.listeners.postmaster-ingress.concurrency")).isEqualTo("8");
        assertThat(postmaster.getProperty("cheeseim.queue.listeners.postmaster-history.concurrency")).isNull();
        assertThat(postmaster.getProperty("cheeseim.conversation-seq.deployment-mode")).isNull();
        assertThat(postmaster.getProperty("cheeseim.conversation-seq.single-reserve-size")).isNull();
        assertThat(postmaster.getProperty("cheeseim.conversation-seq.group-reserve-size")).isNull();
        assertThat(postmaster.getProperty("cheeseim.queue.kafka.topics.topic-partitions.ingress")).isEqualTo("64");
        assertThat(postmaster.getProperty("cheeseim.queue.kafka.topics.topic-partitions.delivery")).isNull();
        assertThat(postmaster.getProperty("cheeseim.queue.kafka.topics.topic-partitions.group-fanout")).isEqualTo("64");
        assertThat(postmaster.getProperty("cheeseim.queue.kafka.topics.topic-partitions.offlinepush")).isEqualTo("64");
        assertThat(postmaster.getProperty("cheeseim.queue.kafka.topics.topic-partitions.history")).isNull();

        ConfigurableEnvironment postdepot = loadEnvironment("application-postdepot", List.of("cluster"), clusterEnv);
        assertThat(postdepot.getProperty("cheeseim.object-storage.enabled")).isEqualTo("true");
        assertThat(postdepot.getProperty("cheeseim.media.attachment-token.ttl-seconds")).isEqualTo("600");
    }

    @Test
    void opsCliShouldLoadSharedKafkaTopicsAndDisableWebServer() {
        ConfigurableEnvironment ops = loadEnvironment(
                "application-ops",
                List.of(),
                Map.of("KAFKA_BOOTSTRAP_SERVERS", "kafka:9092")
        );

        assertThat(ops.getProperty("spring.main.web-application-type")).isEqualTo("none");
        assertThat(ops.getProperty("cheeseim.runtime.mode")).isEqualTo("cluster");
        assertThat(ops.getProperty("cheeseim.storage.enabled-domains")).isEqualTo("business");
        assertThat(ops.getProperty("cheeseim.queue.type")).isEqualTo("kafka");
        assertThat(ops.getProperty("cheeseim.queue.kafka.topics.auto-create-enabled")).isEqualTo("false");
        assertThat(ops.getProperty("cheeseim.queue.kafka.topics.topic-partitions.ingress")).isEqualTo("64");
        assertThat(ops.getProperty("cheeseim.queue.kafka.topics.topic-partitions.delivery")).isNull();
        assertThat(ops.getProperty("cheeseim.queue.kafka.topics.topic-partitions.group-fanout")).isEqualTo("64");
        assertThat(ops.getProperty("cheeseim.queue.kafka.topics.topic-partitions.offlinepush")).isEqualTo("64");
        assertThat(ops.getProperty("cheeseim.queue.kafka.topics.topic-partitions.history")).isNull();
        assertThat(ops.getProperty("cheeseim.queue.dlt.operations.enabled")).isEqualTo("true");
    }

    @Test
    void logbackSpringShouldRenderColorizedCompactConsoleAndSilenceChronicleNoise(@TempDir Path tempDir) {
        ConfigurableEnvironment env = loadEnvironment(
                "application-posthub",
                List.of(),
                Map.of("LOG_HOME", tempDir.toString())
        );
        assertThat(env.getProperty("spring.output.ansi.enabled")).isEqualTo("always");

        AnsiOutput.setEnabled(AnsiOutput.Enabled.ALWAYS);
        LogbackLoggingSystem system = new LogbackLoggingSystem(getClass().getClassLoader());
        try {
            system.beforeInitialize();
            system.initialize(new LoggingInitializationContext(env), "classpath:logback-spring.xml", null);

            LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
            List<String> warnings = context.getStatusManager().getCopyOfStatusList().stream()
                    .filter(s -> s.getLevel() >= Status.WARN)
                    .map(Status::getMessage)
                    .toList();
            assertThat(warnings).as("logback-spring.xml must initialize without warnings").isEmpty();

            assertThat(context.getLogger("net.openhft.chronicle.threads.DiskSpaceMonitor").getEffectiveLevel())
                    .isEqualTo(Level.WARN);
            assertThat(context.getLogger("net.openhft.chronicle.core.internal.announcer.InternalAnnouncer").getEffectiveLevel())
                    .isEqualTo(Level.WARN);
            assertThat(context.getLogger("org.jooq.impl.DefaultExecuteContext.logVersionSupport").getEffectiveLevel())
                    .isEqualTo(Level.ERROR);
            assertThat(context.getLogger("postoffice").getAppender("POSTOFFICE_FILE")).isNotNull();

            ConsoleAppender<ILoggingEvent> console =
                    (ConsoleAppender<ILoggingEvent>) context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("CONSOLE");
            assertThat(console).isNotNull();
            Encoder<ILoggingEvent> encoder = console.getEncoder();
            LoggingEvent event = new LoggingEvent(
                    "test",
                    context.getLogger("postoffice"),
                    Level.INFO,
                    "TCP listening on :5148",
                    null,
                    null
            );
            event.setThreadName("cq-ingress-0");
            String rendered = new String(encoder.encode(event), StandardCharsets.UTF_8);
            assertThat(rendered)
                    .contains("\u001B[")
                    .contains("[cq-ingress-0")
                    .contains("postoffice")
                    .contains("TCP listening on :5148");
        } finally {
            system.cleanUp();
        }
    }

    private static ConfigurableEnvironment loadEnvironment(
            String configName,
            List<String> profiles,
            Map<String, Object> extraProperties) {
        StandardEnvironment environment = new StandardEnvironment();
        Map<String, Object> overrides = new LinkedHashMap<>(extraProperties);
        overrides.put("spring.config.name", configName);
        if (!profiles.isEmpty()) {
            environment.setActiveProfiles(profiles.toArray(String[]::new));
        }
        environment.getPropertySources().addFirst(new MapPropertySource("testOverrides", overrides));
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        return environment;
    }
}
