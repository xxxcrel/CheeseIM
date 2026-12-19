package com.cheeseocean.im.common.core.startup;

import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.QueueListenerControl;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证通用启动摘要在单模块独立部署与 {@code all-in-one} 聚合模式下的输出契约。
 *
 * @author xxxcrel
 */
class StartupSummaryRunnerTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(StartupSummaryAutoConfiguration.class));

    @Test
    void postofficeStandaloneShouldIncludeGatewayEndpointsAndSkipDisabledHttpPort() {
        NodeIdentityProvider nodeIdentity = new NodeIdentityProvider(
                "po-node-1", null, "cheese-im-postoffice", "default", "1.0.0", "abc", "", "standalone");
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        contextRunner
                .withBean(NodeIdentityProvider.class, () -> nodeIdentity)
                .withBean(QueueAdapter.class, () -> queueAdapter)
                .withPropertyValues(
                        "spring.application.name=cheese-im-postoffice",
                        "cheeseim.runtime.mode=standalone",
                        "server.port=-1",
                        "management.server.port=19080",
                        "cheeseim.postoffice.websocket.port=5147",
                        "cheeseim.postoffice.tcp.port=5148",
                        "cheeseim.postoffice.direct-push.port=5149",
                        "dubbo.application.name=cheese-im-postoffice",
                        "dubbo.protocol.port=20880",
                        "dubbo.registry.address=consul://localhost:8500")
                .run(context -> {
                    StartupSummaryRunner runner = context.getBean(StartupSummaryRunner.class);
                    String summary = runner.buildSummary();

                    assertThat(summary)
                            .contains("CheeseIM Startup Summary (postoffice)")
                            .contains("cheese-im-postoffice (node: po-node-1)")
                            .doesNotContain("HTTP ")
                            .contains(":19080/actuator")
                            .contains(":5147/ws")
                            .contains(":5148")
                            .contains(":5149")
                            .contains(":20880 (consul://localhost:8500)")
                            .contains("chronicle (producer-only)")
                            .contains("Gateway");
                });
    }

    @Test
    void postmasterStandaloneShouldIncludeStorageTopicsAndPipelineSummary() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        QueueListenerControl control = mock(QueueListenerControl.class);
        when(control.list()).thenReturn(List.of(
                new QueueListenerControl.ListenerSnapshot("l1", "ingress", "kafka", true, false, 0),
                new QueueListenerControl.ListenerSnapshot("l2", "history", "kafka", true, false, 0),
                new QueueListenerControl.ListenerSnapshot("l3", "group-fanout", "kafka", true, false, 0)));

        contextRunner
                .withBean(QueueAdapter.class, () -> queueAdapter)
                .withBean(QueueListenerControl.class, () -> control)
                .withPropertyValues(
                        "spring.application.name=cheese-im-postmaster",
                        "cheeseim.runtime.mode=cluster",
                        "server.port=-1",
                        "management.server.port=19081",
                        "cheeseim.storage.type=postgres",
                        "cheeseim.storage.enabled-domains=business,history",
                        "cheeseim.queue.type=kafka",
                        "dubbo.application.name=cheese-im-postmaster",
                        "dubbo.protocol.port=20881",
                        "dubbo.registry.address=consul://consul:8500")
                .run(context -> {
                    String summary = context.getBean(StartupSummaryRunner.class).buildSummary();

                    assertThat(summary)
                            .contains("CheeseIM Startup Summary (postmaster)")
                            .doesNotContain("HTTP ")
                            .doesNotContain("WebSocket")
                            .contains("postgres (domains: business, history)")
                            .contains("kafka (topics: group-fanout, history, ingress)")
                            .contains("Pipeline");
                });
    }

    @Test
    void allInOneShouldPrintSingleConsolidatedOverviewWithoutPerModuleDetailLines() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        QueueListenerControl control = mock(QueueListenerControl.class);
        when(control.list()).thenReturn(List.of(
                new QueueListenerControl.ListenerSnapshot("l1", "ingress", "chronicle", true, false, 0),
                new QueueListenerControl.ListenerSnapshot("l2", "delivery", "chronicle", true, false, 0)));

        contextRunner
                .withBean(QueueAdapter.class, () -> queueAdapter)
                .withBean(QueueListenerControl.class, () -> control)
                .withPropertyValues(
                        "spring.application.name=cheese-im-all-in-one",
                        "cheeseim.runtime.mode=all-in-one",
                        "server.port=18079",
                        "management.server.port=19079",
                        "cheeseim.postoffice.websocket.port=5147",
                        "cheeseim.postoffice.tcp.port=5148",
                        "cheeseim.postoffice.direct-push.port=5149",
                        "cheeseim.storage.type=postgres",
                        "cheeseim.storage.enabled-domains=business,history",
                        "dubbo.application.name=cheese-im-all-in-one",
                        "dubbo.registry.register=false",
                        "dubbo.registry.subscribe=false",
                        "dubbo.protocol.injvm=true")
                .run(context -> {
                    String summary = context.getBean(StartupSummaryRunner.class).buildSummary();

                    assertThat(summary)
                            .contains("CheeseIM Startup Summary\n")
                            .contains(":18079")
                            .contains(":19079/actuator")
                            .contains(":5147/ws")
                            .contains(":5148")
                            .contains(":5149")
                            .contains("injvm-only")
                            .contains("postgres (domains: business, history)")
                            .contains("chronicle (topics: delivery, ingress)")
                            .doesNotContain("Gateway")
                            .doesNotContain("Pipeline")
                            .doesNotContain("Protection")
                            .doesNotContain("PushVendors")
                            .doesNotContain("MediaTasks");
                });
    }

    @Test
    void summaryCanBeDisabledViaProperty() {
        contextRunner
                .withPropertyValues("cheeseim.startup.summary.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(StartupSummaryRunner.class));
    }
}
