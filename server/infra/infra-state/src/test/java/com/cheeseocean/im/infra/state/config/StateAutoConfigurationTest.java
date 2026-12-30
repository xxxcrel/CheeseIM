package com.cheeseocean.im.infra.state.config;

import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.idempotency.IdempotencyStore;
import com.cheeseocean.im.common.core.store.login.LoginLeaseStore;
import com.cheeseocean.im.common.core.store.route.OnlineRouteHeartbeatWriter;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettucePoolingClientConfiguration;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * @author xxxcrel
 */
class StateAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    StateStoreAutoConfigurer.class,
                    IdempotencyStoreAutoConfiguration.class))
            .withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
            .withBean(ObjectMapper.class, ObjectMapper::new);

    @Test
    void idempotencyStoreShouldWireEvenWhenFullStateAutoConfigIsDisabled() {
        contextRunner
                .withPropertyValues("cheeseim.state.auto-config-enabled=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(IdempotencyStore.class);
                    assertThat(context).doesNotHaveBean(ConversationStateStore.class);
                    assertThat(context).doesNotHaveBean(OnlineRouteService.class);
                    assertThat(context).doesNotHaveBean(LoginLeaseStore.class);
                });
    }

    @Test
    void fullStateAutoConfigShouldWireRouteAndLoginLeasePortsOnSingleBean() {
        contextRunner
                .withPropertyValues("spring.data.redis.host=localhost")
                .run(context -> {
                    assertThat(context).hasSingleBean(IdempotencyStore.class);
                    assertThat(context).hasSingleBean(OnlineRouteService.class);
                    assertThat(context).hasSingleBean(OnlineRouteHeartbeatWriter.class);
                    assertThat(context.getBean(OnlineRouteService.class))
                            .isSameAs(context.getBean(OnlineRouteHeartbeatWriter.class));
                    assertThat(context).hasSingleBean(LoginLeaseStore.class);
                });
    }

    @Test
    void pooledLettuceFactoryShouldDisableShareNativeConnectionByDefault() {
        contextRunner
                .withPropertyValues("spring.data.redis.host=localhost")
                .withBean(LettuceConnectionFactory.class, () -> {
                    LettuceConnectionFactory factory = new LettuceConnectionFactory(
                            new RedisStandaloneConfiguration("localhost", 6379),
                            LettucePoolingClientConfiguration.builder().build());
                    factory.setShareNativeConnection(true);
                    return factory;
                }, bd -> bd.setInitMethodName(null))
                .run(context -> {
                    LettuceConnectionFactory factory = context.getBean(LettuceConnectionFactory.class);
                    assertThat(factory.getShareNativeConnection()).isFalse();
                });
    }

    @Test
    void pooledLettuceFactoryShouldKeepShareNativeConnectionWhenExplicitlyEnabled() {
        contextRunner
                .withPropertyValues(
                        "spring.data.redis.host=localhost",
                        "cheeseim.state.redis.share-native-connection=true")
                .withBean(LettuceConnectionFactory.class, () -> {
                    LettuceConnectionFactory factory = new LettuceConnectionFactory(
                            new RedisStandaloneConfiguration("localhost", 6379),
                            LettucePoolingClientConfiguration.builder().build());
                    factory.setShareNativeConnection(true);
                    return factory;
                }, bd -> bd.setInitMethodName(null))
                .run(context -> {
                    LettuceConnectionFactory factory = context.getBean(LettuceConnectionFactory.class);
                    assertThat(factory.getShareNativeConnection()).isTrue();
                });
    }
}
