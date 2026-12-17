package com.cheeseocean.im.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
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
            "postdesk", "postbook", "postdepot", "postoffice", "postmaster", "postman", "postbox"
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
    void allInOneShouldResolveCleanlyWithoutCrossModulePollution() {
        ConfigurableEnvironment env = loadEnvironment("application-all", List.of(), Map.of());

        assertThat(env.getProperty("spring.application.name")).isEqualTo("cheese-im-all-in-one");
        assertThat(env.getProperty("cheeseim.runtime.mode")).isEqualTo("all-in-one");
        assertThat(env.getProperty("server.port")).isEqualTo("18079");
        assertThat(env.getProperty("management.server.port")).isEqualTo("19079");
        assertThat(env.getProperty("management.endpoint.health.group.readiness.include"))
                .isEqualTo("readinessState,storage,redis");
        assertThat(env.getProperty("cheeseim.storage.type")).isEqualTo("postgres");
        assertThat(env.getProperty("cheeseim.storage.enabled-domains")).isEqualTo("business,history");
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
    }

    @ParameterizedTest
    @CsvSource({
            "postdesk,   18079, 19079, none,             'readinessState,redis',         false",
            "postbook,   18085, 19085, business,         'readinessState,storage,redis', true",
            "postdepot,  18086, 19086, business,         'readinessState,storage,redis', true",
            "postoffice, -1,    19080, none,             'readinessState,redis',         true",
            "postmaster, -1,    19081, 'business,history','readinessState,storage,redis',true",
            "postman,    -1,    19083, business,         'readinessState,storage,redis', true",
            "postbox,    -1,    19082, none,             'readinessState,redis',         true"
    })
    void standaloneServicesShouldResolveExpectedProcessMetadata(
            String service,
            String expectedPort,
            String expectedManagementPort,
            String expectedDomains,
            String expectedReadiness,
            String expectedDubboRegister) {
        ConfigurableEnvironment env = loadEnvironment("application-" + service, List.of(), Map.of());

        assertThat(env.getProperty("spring.application.name")).isEqualTo("cheese-im-" + service);
        assertThat(env.getProperty("dubbo.application.name")).isEqualTo("cheese-im-" + service);
        assertThat(env.getProperty("cheeseim.runtime.mode")).isEqualTo("standalone");
        assertThat(env.getProperty("server.port")).isEqualTo(expectedPort);
        assertThat(env.getProperty("management.server.port")).isEqualTo(expectedManagementPort);
        assertThat(env.getProperty("management.endpoint.health.group.readiness.include"))
                .isEqualTo(expectedReadiness);
        if (env.containsProperty("cheeseim.storage.enabled-domains")) {
            assertThat(env.getProperty("cheeseim.storage.enabled-domains")).isEqualTo(expectedDomains);
        }
        assertThat(env.getProperty("dubbo.registry.register")).isEqualTo(expectedDubboRegister);
        assertThat(env.getProperty("spring.data.redis.database")).isEqualTo("0");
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
        assertThat(postdesk.getProperty("cheeseim.api.rate-limit.trusted-proxy-hops")).isEqualTo("1");

        ConfigurableEnvironment postbox = loadEnvironment("application-postbox", List.of("cluster"), clusterEnv);
        assertThat(postbox.getProperty("cheeseim.runtime.mode")).isEqualTo("cluster");
        assertThat(postbox.getProperty("cheeseim.queue.type")).isEqualTo("kafka");
        assertThat(postbox.getProperty("cheeseim.queue.consumer.max-attempts")).isEqualTo("6");
        assertThat(postbox.getProperty("cheeseim.queue.consumer.retry-interval-millis")).isEqualTo("4000");
        assertThat(postbox.getProperty("cheeseim.queue.kafka.topics.topic-partitions.delivery")).isEqualTo("128");
        assertThat(postbox.getProperty("cheeseim.storage.enabled-domains")).isEqualTo("none");

        ConfigurableEnvironment postmaster = loadEnvironment("application-postmaster", List.of("cluster"), clusterEnv);
        assertThat(postmaster.getProperty("cheeseim.queue.consumer.retry-interval-millis")).isEqualTo("1000");
        assertThat(postmaster.getProperty("cheeseim.storage.postgres.prepare-threshold")).isEqualTo("0");
        assertThat(postmaster.getProperty("cheeseim.queue.listeners.postmaster-ingress.concurrency")).isEqualTo("8");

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
        assertThat(ops.getProperty("cheeseim.queue.kafka.topics.topic-partitions.delivery")).isEqualTo("128");
        assertThat(ops.getProperty("cheeseim.queue.dlt.operations.enabled")).isEqualTo("true");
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
