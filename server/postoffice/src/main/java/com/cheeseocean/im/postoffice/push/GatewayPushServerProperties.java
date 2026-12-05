package com.cheeseocean.im.postoffice.push;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * postoffice 直连推流服务端配置（供 postman 持久通道直推在线消息与踢线命令）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "cheeseim.postoffice.direct-push")
public class GatewayPushServerProperties {

    private boolean enabled = false;
    private String host = "0.0.0.0";
    private String advertiseHost = "";
    private int port = 5149;
    private String authToken = "";
    private int maxFrameBytes = 4 * 1024 * 1024;
    private int workerThreads = Math.max(4, Runtime.getRuntime().availableProcessors());
    private int workerQueueCapacity = 8192;
    private long endpointTtlSeconds = 60L;
    private long heartbeatIntervalMs = 20_000L;

    public int getMaxFrameBytes() {
        return Math.max(64 * 1024, maxFrameBytes);
    }

    public int getWorkerThreads() {
        return Math.max(2, workerThreads);
    }

    public int getWorkerQueueCapacity() {
        return Math.max(256, workerQueueCapacity);
    }

    public long getEndpointTtlSeconds() {
        return Math.max(15L, endpointTtlSeconds);
    }

    public long getHeartbeatIntervalMs() {
        return Math.max(5_000L, heartbeatIntervalMs);
    }
}
