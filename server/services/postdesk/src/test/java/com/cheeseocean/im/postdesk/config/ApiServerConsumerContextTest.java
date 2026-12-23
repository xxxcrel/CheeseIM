package com.cheeseocean.im.postdesk.config;

import com.cheeseocean.im.common.api.connection.KickoffCommandService;
import com.cheeseocean.im.common.api.conversation.ConversationControlEventQueryService;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ConversationSyncService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.friend.FriendRelationService;
import com.cheeseocean.im.common.api.group.GroupMembershipCommandService;
import com.cheeseocean.im.common.api.group.GroupMembershipQueryService;
import com.cheeseocean.im.common.api.media.MediaService;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.message.MessageMutationService;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.api.message.MessageSender;
import com.cheeseocean.im.common.api.user.UserInfoService;
import com.cheeseocean.im.common.api.user.UserSecurityService;
import com.cheeseocean.im.postdesk.PostDesk;
import com.cheeseocean.im.postdesk.auth.AccessTokenSessionResolver;
import com.cheeseocean.im.postdesk.auth.ApiAuthenticationInterceptor;
import com.cheeseocean.im.postdesk.auth.CurrentPrincipalArgumentResolver;
import com.cheeseocean.im.postdesk.auth.ServerApiAuthInterceptor;
import com.cheeseocean.im.postdesk.controller.AuthController;
import com.cheeseocean.im.postdesk.controller.BlacklistController;
import com.cheeseocean.im.postdesk.controller.ConversationController;
import com.cheeseocean.im.postdesk.controller.FriendController;
import com.cheeseocean.im.postdesk.controller.GroupController;
import com.cheeseocean.im.postdesk.controller.MediaController;
import com.cheeseocean.im.postdesk.controller.ServerAdminController;
import com.cheeseocean.im.postdesk.controller.UserController;
import com.cheeseocean.im.postdesk.facade.ConversationFacade;
import com.cheeseocean.im.postdesk.facade.FriendFacade;
import com.cheeseocean.im.postdesk.facade.GroupFacade;
import com.cheeseocean.im.postdesk.facade.MediaFacade;
import com.cheeseocean.im.postdesk.facade.UserFacade;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.spring.ReferenceBean;
import org.apache.dubbo.config.spring.ServiceBean;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 独立 API 的真实 Spring/Dubbo consumer 装配验收。
 *
 * @author xxxcrel
 */
class ApiServerConsumerContextTest {

    private static final Set<Class<?>> WRITE_CONTRACTS = Set.of(
            FriendRelationService.class,
            UserInfoService.class, UserSecurityService.class,
            ConversationService.class, ConversationSyncService.class,
            ReadStateService.class, MessageMutationService.class,
            GroupMembershipCommandService.class, MessageSender.class,
            KickoffCommandService.class, MediaService.class);

    private static final Set<Class<?>> READ_CONTRACTS = Set.of(
            ConversationControlEventQueryService.class, MessageHistoryQueryService.class,
            GroupMembershipQueryService.class, OnlineRouteQueryService.class);

    @Test
    void consumerOnlyContextShouldWireAllHttpDependenciesWithUniqueReferencesAndSafeWriteRetries() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        new WebApplicationContextRunner()
                .withUserConfiguration(PostDesk.class)
                .withBean(StringRedisTemplate.class, () -> redisTemplate)
                .withPropertyValues(
                        "cheeseim.state.auto-config-enabled=false",
                        "cheeseim.auth.token.secret=test-im-token-secret-at-least-32-chars-001!",
                        "cheeseim.server-api.secret=test-server-api-secret-at-least-16!",
                        "dubbo.application.name=api-consumer-context-test",
                        "dubbo.application.qos-enable=false",
                        "dubbo.application.register-consumer=false",
                        "dubbo.metrics.export-metrics-service=false",
                        "dubbo.registry.address=N/A",
                        "dubbo.registry.register=false",
                        "dubbo.consumer.injvm=false",
                        "dubbo.consumer.init=false",
                        "dubbo.consumer.check=false",
                        "dubbo.consumer.retries=2",
                        "dubbo.consumer.timeout=5000")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBeansOfType(ServiceBean.class)).isEmpty();

                    @SuppressWarnings("rawtypes")
                    Map<String, ReferenceBean> rawReferences = context.getBeansOfType(ReferenceBean.class);
                    List<ReferenceBean<?>> references = rawReferences.values().stream()
                            .<ReferenceBean<?>>map(ref -> ref)
                            .toList();
                    assertThat(references).hasSize(WRITE_CONTRACTS.size() + READ_CONTRACTS.size());
                    assertThat(references).extracting(ReferenceBean::getInterfaceClass)
                            .containsExactlyInAnyOrderElementsOf(allContracts());
                    for (ReferenceBean<?> reference : references) {
                        Class<?> contract = reference.getInterfaceClass();
                        assertThat(context.getBeanNamesForType(contract)).hasSize(1);
                        assertThat(context.getBean(contract)).isSameAs(reference.getObject());
                        ReferenceConfig<?> config = reference.getReferenceConfig();
                        assertThat(config).isNotNull();
                        assertThat(config.isCheck()).isFalse();
                        @SuppressWarnings("deprecation")
                        Boolean injvm = config.getConsumer().isInjvm();
                        assertThat(injvm).isFalse();
                        assertThat(config.getConsumer().getRetries()).isEqualTo(2);
                        assertThat(config.getConsumer().getTimeout()).isEqualTo(5000);
                        if (WRITE_CONTRACTS.contains(contract)) {
                            assertThat(config.getRetries()).as(contract.getSimpleName()).isZero();
                        } else {
                            // 百万 DAU 重连风暴防护：热点只读契约同样禁自动重试并设置并发上限。
                            assertThat(config.getRetries()).as(contract.getSimpleName()).isZero();
                            assertThat(config.getActives()).as(contract.getSimpleName()).isEqualTo(100);
                        }
                        assertThat(config.getScopeModel().getConfigManager().getServices()).isEmpty();
                        for (var module : config.getScopeModel().getApplicationModel().getModuleModels()) {
                            assertThat(module.getConfigManager().getServices()).isEmpty();
                            assertThat(module.getServiceRepository().getExportedServices()).isEmpty();
                        }
                    }

                    for (Class<?> adapter : List.of(AuthController.class, ServerAdminController.class,
                            UserController.class, FriendController.class, BlacklistController.class,
                            ConversationController.class, GroupController.class, MediaController.class,
                            UserFacade.class, FriendFacade.class, ConversationFacade.class,
                            GroupFacade.class, MediaFacade.class, AccessTokenSessionResolver.class,
                            ApiAuthenticationInterceptor.class, ServerApiAuthInterceptor.class,
                            CurrentPrincipalArgumentResolver.class)) {
                        Object bean = context.getBean(adapter);
                        assertThat(bean).isNotNull();
                        for (var field : adapter.getDeclaredFields()) {
                            if (!allContracts().contains(field.getType())) {
                                continue;
                            }
                            assertThat(Modifier.isFinal(field.getModifiers())).isTrue();
                            assertThat(ReflectionTestUtils.getField(bean, field.getName()))
                                    .as(adapter.getSimpleName() + "." + field.getName())
                                    .isSameAs(context.getBean(field.getType()));
                        }
                    }
                });
    }

    private static Set<Class<?>> allContracts() {
        Set<Class<?>> contracts = new HashSet<>(WRITE_CONTRACTS);
        contracts.addAll(READ_CONTRACTS);
        return contracts;
    }
}
