package com.cheeseocean.im.infra.ops;

import com.cheeseocean.im.common.api.enums.OpsModuleEnum;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.node.NodeIdentity;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Consul {@code cheeseim-node} 存活目录静态注册器。
 *
 * <p>仅在启用 Consul 且非 {@code all-in-one} 模式下工作：Check 绑定 {@code /actuator/health/liveness}，
 * Meta 仅写入启动期静态身份（运行期零重注册），异常后台退避重试不阻塞业务启动。</p>
 *
 * @author xxxcrel
 */
public class ConsulNodeRegistrar implements DisposableBean {

    private static final String REGISTER_PATH = "/v1/agent/service/register";
    private static final String DEREGISTER_PATH_PREFIX = "/v1/agent/service/deregister/";
    private static final String LIVENESS_PATH = "/actuator/health/liveness";
    private static final String DEFAULT_CONSUL_URL = "http://127.0.0.1:8500";
    private static final String LOOPBACK_HOST = "127.0.0.1";

    private final OpsAgentProperties properties;
    private final NodeIdentityProvider identityProvider;
    private final Environment environment;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private final ScheduledExecutorService retryExecutor;
    private final AtomicBoolean registered = new AtomicBoolean(false);
    private volatile boolean stopped;

    public ConsulNodeRegistrar(
            OpsAgentProperties properties,
            NodeIdentityProvider identityProvider,
            Environment environment,
            ObjectMapper objectMapper,
            RestClient restClient) {
        this.properties = properties;
        this.identityProvider = identityProvider;
        this.environment = environment;
        this.objectMapper = objectMapper;
        this.restClient = restClient == null ? RestClient.create() : restClient;
        this.retryExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ops-consul-registrar");
            thread.setDaemon(true);
            return thread;
        });
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        NodeIdentity id = identityProvider.getIdentity();
        if (!properties.isConsulRegisterEnabled() || id.module() == OpsModuleEnum.ALL_IN_ONE) {
            return;
        }
        scheduleRegister(0L, 1);
    }

    private void scheduleRegister(long delaySeconds, int attempt) {
        if (stopped) {
            return;
        }
        retryExecutor.schedule(() -> {
            if (stopped) {
                return;
            }
            if (registerOnce()) {
                registered.set(true);
                return;
            }
            long nextDelay = Math.min(30L, 1L << Math.min(attempt, 4));
            scheduleRegister(nextDelay, attempt + 1);
        }, delaySeconds, TimeUnit.SECONDS);
    }

    private boolean registerOnce() {
        NodeIdentity id = identityProvider.getIdentity();
        String serviceId = buildServiceId(id);
        String host = resolveAdvertiseHost();
        int managementPort = resolveManagementPort(id.module());
        String baseUrl = trimTrailingSlash(properties.getConsulUrl());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ID", serviceId);
        payload.put("Name", OpsConstants.CONSUL_SERVICE_NAME);
        payload.put("Address", host);
        payload.put("Port", managementPort);
        payload.put("Tags", List.of("cluster:" + id.clusterId(), "module:" + id.module().getModuleKey()));

        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("nodeId", id.nodeId());
        meta.put("module", id.module().getModuleKey());
        meta.put("applicationName", id.module().getApplicationName());
        meta.put("clusterId", id.clusterId());
        meta.put("version", id.version());
        meta.put("gitSha", id.gitSha());
        meta.put("startedAt", Long.toString(id.startedAtMs()));
        payload.put("Meta", meta);

        Map<String, Object> check = new LinkedHashMap<>();
        check.put("HTTP", "http://" + host + ":" + managementPort + LIVENESS_PATH);
        check.put("Interval", Math.max(5, properties.getCheckIntervalSeconds()) + "s");
        check.put("Timeout", "2s");
        check.put("DeregisterCriticalServiceAfter",
                Math.max(1, properties.getDeregisterCriticalAfterMinutes()) + "m");
        payload.put("Check", check);

        try {
            String json = objectMapper.writeValueAsString(payload);
            ResponseEntity<String> response = restClient.put()
                    .uri(baseUrl + REGISTER_PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(json)
                    .retrieve()
                    .toEntity(String.class);
            if (response.getStatusCode().is2xxSuccessful()) {
                CommonLoggers.OPS.info(
                        "Registered {} in Consul: serviceId={}, address={}:{}",
                        OpsConstants.CONSUL_SERVICE_NAME, serviceId, host, managementPort);
                return true;
            }
            CommonLoggers.OPS.warn(
                    "event=consul_register_rejected service={} status={} serviceId={}",
                    OpsConstants.CONSUL_SERVICE_NAME, response.getStatusCode(), serviceId);
            return false;
        } catch (Exception ex) {
            CommonLoggers.OPS.warn("event=consul_register_failed service={} serviceId={} exception={}",
                    OpsConstants.CONSUL_SERVICE_NAME, serviceId, SafeLogSanitizer.exceptionSummary(ex));
            return false;
        }
    }

    @Override
    public void destroy() {
        stopped = true;
        retryExecutor.shutdownNow();
        if (!registered.get()) {
            return;
        }
        String serviceId = buildServiceId(identityProvider.getIdentity());
        String baseUrl = trimTrailingSlash(properties.getConsulUrl());
        try {
            restClient.put()
                    .uri(baseUrl + DEREGISTER_PATH_PREFIX + serviceId)
                    .retrieve()
                    .toBodilessEntity();
            CommonLoggers.OPS.info("Deregistered {} from Consul: serviceId={}",
                    OpsConstants.CONSUL_SERVICE_NAME, serviceId);
        } catch (Exception ex) {
            CommonLoggers.OPS.warn("event=consul_deregister_failed service={} serviceId={} exception={}",
                    OpsConstants.CONSUL_SERVICE_NAME, serviceId, SafeLogSanitizer.exceptionSummary(ex));
        }
    }

    private String resolveAdvertiseHost() {
        if (properties.getAdvertiseHost() != null && !properties.getAdvertiseHost().isBlank()) {
            return properties.getAdvertiseHost().trim();
        }
        String mgmtAddress = environment.getProperty("management.server.address");
        if (mgmtAddress != null && !mgmtAddress.isBlank() && !"0.0.0.0".equals(mgmtAddress.trim())) {
            return mgmtAddress.trim();
        }
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nic = interfaces.nextElement();
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                    continue;
                }
                Enumeration<InetAddress> addresses = nic.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress addr = addresses.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && addr.isSiteLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
            // 退回回环地址
        }
        return LOOPBACK_HOST;
    }

    private int resolveManagementPort(OpsModuleEnum module) {
        Integer port = environment.getProperty("management.server.port", Integer.class);
        if (port != null && port > 0) {
            return port;
        }
        Integer serverPort = environment.getProperty("server.port", Integer.class);
        if (serverPort != null && serverPort > 0) {
            return serverPort;
        }
        return module.getDefaultManagementPort();
    }

    private static String buildServiceId(NodeIdentity identity) {
        return identity.module().getModuleKey() + "-" + identity.nodeId();
    }

    private static String trimTrailingSlash(String url) {
        if (url == null || url.isBlank()) {
            return DEFAULT_CONSUL_URL;
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
