package com.cheeseocean.im.common.core.startup;

import com.cheeseocean.im.common.api.enums.OpsModuleEnum;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderRegistry;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.QueueListenerControl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * 进程就绪后输出克制、低噪启动摘要：独立模块输出本模块端点与核心装配，{@code all-in-one} 仅输出单份汇总视图。
 *
 * @author xxxcrel
 */
@Order(Ordered.LOWEST_PRECEDENCE)
public class StartupSummaryRunner implements ApplicationListener<ApplicationReadyEvent> {

    private static final Logger LOG = LoggerFactory.getLogger(StartupSummaryRunner.class);
    private static final String OPS_CLI_APP_NAME = "cheese-im-ops-cli";
    private static final String OPS_CENTER_APP_NAME = "cheese-im-ops-center";
    private static final List<String> PUSH_VENDORS = List.of("apns", "fcm", "huawei", "xiaomi", "jpush");

    private final Environment environment;
    private final ObjectProvider<NodeIdentityProvider> nodeIdentityProvider;
    private final ObjectProvider<QueueAdapter> queueAdapter;
    private final ObjectProvider<QueueListenerControl> queueListenerControl;
    private final ObjectProvider<ObjectStorageProviderRegistry> objectStorageRegistry;
    private final List<StartupSummaryContributor> contributors;

    public StartupSummaryRunner(
            Environment environment,
            ObjectProvider<NodeIdentityProvider> nodeIdentityProvider,
            ObjectProvider<QueueAdapter> queueAdapter,
            ObjectProvider<QueueListenerControl> queueListenerControl,
            ObjectProvider<ObjectStorageProviderRegistry> objectStorageRegistry,
            ObjectProvider<StartupSummaryContributor> contributors) {
        this.environment = environment;
        this.nodeIdentityProvider = nodeIdentityProvider;
        this.queueAdapter = queueAdapter;
        this.queueListenerControl = queueListenerControl;
        this.objectStorageRegistry = objectStorageRegistry;
        this.contributors = contributors == null
                ? List.of()
                : contributors.orderedStream().toList();
    }

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (event.getApplicationContext().getParent() != null) {
            return;
        }
        String appName = resolveApplicationName();
        if (OPS_CLI_APP_NAME.equalsIgnoreCase(appName)) {
            return;
        }
        LOG.info(buildSummary());
    }

    /**
     * 按当前进程环境与已装配组件生成格式化启动摘要文本。
     */
    public String buildSummary() {
        String appName = resolveApplicationName();
        boolean isOpsCenter = OPS_CENTER_APP_NAME.equalsIgnoreCase(appName);
        OpsModuleEnum module = isOpsCenter ? null : OpsModuleEnum.fromApplicationName(appName);
        boolean isAllInOne = module == OpsModuleEnum.ALL_IN_ONE
                || "all-in-one".equalsIgnoreCase(environment.getProperty("cheeseim.runtime.mode"));

        List<StartupSummaryItem> items = new ArrayList<>();
        items.add(new StartupSummaryItem("Application", formatApplicationIdentity(appName, isAllInOne)));
        items.add(new StartupSummaryItem("Mode", formatRuntimeMode()));

        addIfHasText(items, "HTTP", resolveHttpEndpoint());
        addIfHasText(items, "Management", resolveManagementEndpoint());

        if (isAllInOne || module == OpsModuleEnum.POSTOFFICE) {
            addGatewayEndpoints(items);
        }

        if (!isOpsCenter) {
            addIfHasText(items, "Dubbo", resolveDubboEndpoint());
        }

        addIfHasText(items, "Storage", resolveStorageSummary());
        addIfHasText(items, "ObjectStore", resolveObjectStorageSummary());
        addIfHasText(items, "Queue", resolveQueueSummary());

        if (!isAllInOne) {
            appendStandaloneModuleItems(items, appName, module);
        }

        contributors.stream()
                .sorted(Comparator.comparing(contributor -> contributor.getClass().getName()))
                .map(StartupSummaryContributor::contribute)
                .filter(list -> list != null && !list.isEmpty())
                .forEach(items::addAll);

        return renderBox(resolveTitle(isOpsCenter, isAllInOne, module), items);
    }

    private String resolveTitle(boolean isOpsCenter, boolean isAllInOne, OpsModuleEnum module) {
        if (isOpsCenter) {
            return "CheeseOps Startup Summary";
        }
        if (isAllInOne || module == null) {
            return "CheeseIM Startup Summary";
        }
        return "CheeseIM Startup Summary (" + module.getModuleKey() + ")";
    }

    private String formatApplicationIdentity(String appName, boolean isAllInOne) {
        if (isAllInOne || nodeIdentityProvider == null) {
            return appName;
        }
        NodeIdentityProvider provider = nodeIdentityProvider.getIfAvailable();
        if (provider == null || !StringUtils.hasText(provider.getNodeId())) {
            return appName;
        }
        return appName + " (node: " + provider.getNodeId() + ")";
    }

    private String formatRuntimeMode() {
        String mode = environment.getProperty("cheeseim.runtime.mode", "standalone");
        String profiles = resolveProfiles();
        return mode + " (profile: " + profiles + ")";
    }

    private String resolveApplicationName() {
        return environment.getProperty(
                "spring.application.name",
                environment.getProperty("dubbo.application.name", "application"));
    }

    private String resolveProfiles() {
        String[] activeProfiles = environment.getActiveProfiles();
        return activeProfiles.length == 0 ? "default" : String.join(", ", activeProfiles);
    }

    private String resolveHttpEndpoint() {
        if ("none".equalsIgnoreCase(environment.getProperty("spring.main.web-application-type"))) {
            return null;
        }
        Integer port = parsePositivePort(environment.getProperty("server.port"));
        if (port == null) {
            return null;
        }
        String protocol = StringUtils.hasText(environment.getProperty("server.ssl.key-store")) ? "https" : "http";
        String host = resolveBindOrLocalHost(environment.getProperty("server.address"));
        String contextPath = environment.getProperty("server.servlet.context-path", "");
        return protocol + "://" + host + ":" + port + contextPath;
    }

    private String resolveManagementEndpoint() {
        Integer mgmtPort = parsePositivePort(environment.getProperty("management.server.port"));
        if (mgmtPort == null) {
            return null;
        }
        String address = environment.getProperty(
                "management.server.address",
                environment.getProperty("server.address"));
        String host = resolveBindOrLocalHost(address);
        String basePath = environment.getProperty("management.endpoints.web.base-path", "/actuator");
        return "http://" + host + ":" + mgmtPort + basePath;
    }

    private void addGatewayEndpoints(List<StartupSummaryItem> items) {
        String host = resolveHostAddress();

        boolean wsEnabled = environment.getProperty("cheeseim.postoffice.websocket.enabled", Boolean.class, true);
        Integer wsPort = parsePositivePort(environment.getProperty("cheeseim.postoffice.websocket.port"));
        if (wsEnabled && wsPort != null) {
            boolean wsSsl = environment.getProperty("cheeseim.postoffice.websocket.ssl.enabled", Boolean.class, false);
            String path = environment.getProperty("cheeseim.postoffice.websocket.path", "/ws");
            items.add(new StartupSummaryItem("WebSocket", (wsSsl ? "wss://" : "ws://") + host + ":" + wsPort + path));
        }

        boolean tcpEnabled = environment.getProperty("cheeseim.postoffice.tcp.enabled", Boolean.class, true);
        Integer tcpPort = parsePositivePort(environment.getProperty("cheeseim.postoffice.tcp.port"));
        if (tcpEnabled && tcpPort != null) {
            boolean tcpSsl = environment.getProperty("cheeseim.postoffice.tcp.ssl.enabled", Boolean.class, false);
            items.add(new StartupSummaryItem("TCP", (tcpSsl ? "tls://" : "tcp://") + host + ":" + tcpPort));
        }

        boolean directPushEnabled = environment.getProperty("cheeseim.postoffice.direct-push.enabled", Boolean.class, true);
        Integer directPushPort = parsePositivePort(environment.getProperty("cheeseim.postoffice.direct-push.port"));
        if (directPushEnabled && directPushPort != null) {
            String advertiseHost = environment.getProperty("cheeseim.postoffice.direct-push.advertise-host");
            String dpHost = resolveBindOrLocalHost(advertiseHost);
            items.add(new StartupSummaryItem("DirectPush", "tcp://" + dpHost + ":" + directPushPort));
        }
    }

    private String resolveDubboEndpoint() {
        String dubboApp = environment.getProperty("dubbo.application.name");
        String address = environment.getProperty("dubbo.registry.address");
        if (!StringUtils.hasText(dubboApp) && !StringUtils.hasText(address)) {
            return null;
        }
        boolean register = environment.getProperty("dubbo.registry.register", Boolean.class, true);
        boolean subscribe = environment.getProperty("dubbo.registry.subscribe", Boolean.class, true);
        boolean injvm = environment.getProperty("dubbo.consumer.injvm", Boolean.class, false)
                || environment.getProperty("dubbo.protocol.injvm", Boolean.class, false)
                || "injvm".equalsIgnoreCase(environment.getProperty("dubbo.protocol.name"));

        if (!register && !subscribe) {
            return injvm ? "injvm-only" : "registry-disabled";
        }
        String registrySuffix = StringUtils.hasText(address) && !"N/A".equalsIgnoreCase(address)
                ? " (" + address + ")"
                : "";
        if (!register) {
            return "consumer-only" + registrySuffix;
        }
        Integer dubboPort = parsePositivePort(environment.getProperty("dubbo.protocol.port"));
        if (dubboPort != null) {
            return "dubbo://" + resolveHostAddress() + ":" + dubboPort + registrySuffix;
        }
        return StringUtils.hasText(address) ? address : null;
    }

    private String resolveStorageSummary() {
        String rawDomains = environment.getProperty("cheeseim.storage.enabled-domains");
        if (!StringUtils.hasText(rawDomains)) {
            return null;
        }
        List<String> domains = Arrays.stream(rawDomains.split(","))
                .map(String::trim)
                .filter(d -> !d.isEmpty() && !"none".equalsIgnoreCase(d))
                .toList();
        if (domains.isEmpty()) {
            return null;
        }
        String baseType = environment.getProperty("cheeseim.storage.type", "postgres").trim().toLowerCase(Locale.ROOT);
        return baseType + " (domains: " + String.join(", ", domains) + ")";
    }

    private String resolveObjectStorageSummary() {
        if (objectStorageRegistry == null) {
            return null;
        }
        ObjectStorageProviderRegistry registry = objectStorageRegistry.getIfAvailable();
        if (registry == null) {
            return null;
        }
        String providerId = registry.getDefaultProvider().providerId();
        String defaultProfile = registry.getDefaultProfile();
        return providerId + " (profile: " + defaultProfile + ")";
    }

    private String resolveQueueSummary() {
        QueueAdapter adapter = queueAdapter != null ? queueAdapter.getIfAvailable() : null;
        QueueListenerControl control = queueListenerControl != null ? queueListenerControl.getIfAvailable() : null;
        List<QueueListenerControl.ListenerSnapshot> snapshots = control != null ? control.list() : List.of();
        if (adapter == null && snapshots.isEmpty()) {
            return null;
        }
        String backend = environment.getProperty("cheeseim.queue.type", "chronicle").trim().toLowerCase(Locale.ROOT);
        if (snapshots.isEmpty()) {
            return backend + " (producer-only)";
        }
        String topics = snapshots.stream()
                .map(QueueListenerControl.ListenerSnapshot::topic)
                .filter(StringUtils::hasText)
                .distinct()
                .sorted()
                .collect(Collectors.joining(", "));
        return backend + " (topics: " + topics + ")";
    }

    private void appendStandaloneModuleItems(
            List<StartupSummaryItem> items,
            String appName,
            OpsModuleEnum module) {
        if (OPS_CENTER_APP_NAME.equalsIgnoreCase(appName)) {
            boolean consulEnabled = environment.getProperty("cheeseim.ops.center.consul-enabled", Boolean.class, false);
            String consulUrl = environment.getProperty("cheeseim.ops.center.consul-url", "");
            String discovery = consulEnabled && StringUtils.hasText(consulUrl)
                    ? "consul (" + consulUrl + ")"
                    : "static-nodes (consul=disabled)";
            items.add(new StartupSummaryItem("Discovery", discovery));
            return;
        }
        if (module == null) {
            return;
        }
        switch (module) {
            case POSTDESK -> {
                boolean rlEnabled = environment.getProperty("cheeseim.api.rate-limit.enabled", Boolean.class, true);
                int limit = environment.getProperty("cheeseim.api.rate-limit.requests-per-window", Integer.class, 120);
                int windowSec = environment.getProperty("cheeseim.api.rate-limit.window-seconds", Integer.class, 60);
                boolean idemEnabled = environment.getProperty("cheeseim.api.idempotency.enabled", Boolean.class, true);
                String rl = rlEnabled ? "enabled (" + limit + "/" + windowSec + "s)" : "disabled";
                String idem = idemEnabled ? "enabled" : "disabled";
                items.add(new StartupSummaryItem("Protection", "rateLimit=" + rl + ", idempotency=" + idem));
            }
            case POSTOFFICE -> {
                int maxConn = environment.getProperty("cheeseim.postoffice.connection.max-connections", Integer.class, 100000);
                String strategy = environment.getProperty(
                        "cheeseim.postoffice.connection.multi-login-strategy", "SAME_TERMINAL_KICK");
                boolean leaseEnforce = environment.getProperty(
                        "cheeseim.postoffice.login-lease.enforce", Boolean.class, false);
                items.add(new StartupSummaryItem(
                        "Gateway",
                        "maxConn=" + maxConn + ", strategy=" + strategy + ", loginLease=" + (leaseEnforce ? "enforced" : "disabled")));
            }
            case POSTMASTER -> {
                int revokeSec = environment.getProperty("cheeseim.message-mutation.revoke-window-seconds", Integer.class, 120);
                int fanoutBatch = environment.getProperty("cheeseim.delivery.group-fanout.batch-size", Integer.class, 500);
                int nudgeThreads = environment.getProperty("cheeseim.delivery.super-group.nudge-threads", Integer.class, 16);
                items.add(new StartupSummaryItem(
                        "Pipeline",
                        "revokeWindow=" + revokeSec + "s, fanoutBatch=" + fanoutBatch + ", nudgeThreads=" + nudgeThreads));
            }
            case POSTMAN -> {
                int concurrency = environment.getProperty(
                        "cheeseim.queue.listeners.push-delivery.concurrency", Integer.class, 3);
                int batchSize = environment.getProperty(
                        "cheeseim.queue.listeners.push-delivery.batch-size", Integer.class, 200);
                items.add(new StartupSummaryItem("Delivery", "concurrency=" + concurrency + ", batchSize=" + batchSize));
            }
            case POSTBOX -> {
                List<String> activeVendors = PUSH_VENDORS.stream()
                        .filter(v -> environment.getProperty("cheeseim.push." + v + ".enabled", Boolean.class, false))
                        .toList();
                int perVendor = environment.getProperty(
                        "cheeseim.push.executor.max-concurrency-per-vendor", Integer.class, 64);
                String vendorsText = activeVendors.isEmpty() ? "none" : String.join(", ", activeVendors);
                items.add(new StartupSummaryItem(
                        "PushVendors",
                        vendorsText + " (maxConcurrencyPerVendor=" + perVendor + ")"));
            }
            case POSTDEPOT -> {
                boolean worker = environment.getProperty("cheeseim.media.worker.enabled", Boolean.class, true);
                boolean cleanup = environment.getProperty("cheeseim.media.cleanup.enabled", Boolean.class, true);
                boolean reconcile = environment.getProperty("cheeseim.media.reconcile.enabled", Boolean.class, true);
                items.add(new StartupSummaryItem(
                        "MediaTasks",
                        "worker=" + flag(worker) + ", cleanup=" + flag(cleanup) + ", reconcile=" + flag(reconcile)));
            }
            default -> {
            }
        }
    }

    private static String renderBox(String title, List<StartupSummaryItem> items) {
        int labelWidth = items.stream()
                .map(StartupSummaryItem::label)
                .mapToInt(String::length)
                .max()
                .orElse(11);

        StringBuilder builder = new StringBuilder()
                .append('\n')
                .append("==========================================================\n")
                .append(' ')
                .append(title)
                .append('\n');

        for (StartupSummaryItem item : items) {
            builder.append("  ")
                    .append(String.format("%-" + labelWidth + "s", item.label()))
                    .append(" : ")
                    .append(item.value())
                    .append('\n');
        }

        builder.append("==========================================================");
        return builder.toString();
    }

    private static void addIfHasText(List<StartupSummaryItem> items, String label, String value) {
        if (StringUtils.hasText(value)) {
            items.add(new StartupSummaryItem(label, value));
        }
    }

    private static Integer parsePositivePort(String rawPort) {
        if (!StringUtils.hasText(rawPort)) {
            return null;
        }
        try {
            int port = Integer.parseInt(rawPort.trim());
            return port > 0 ? port : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String resolveBindOrLocalHost(String configuredAddress) {
        if (StringUtils.hasText(configuredAddress)
                && !"0.0.0.0".equals(configuredAddress.trim())
                && !"::".equals(configuredAddress.trim())) {
            return configuredAddress.trim();
        }
        return resolveHostAddress();
    }

    private String resolveHostAddress() {
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (UnknownHostException ex) {
            return "127.0.0.1";
        }
    }

    private static String flag(boolean enabled) {
        return enabled ? "enabled" : "disabled";
    }
}
