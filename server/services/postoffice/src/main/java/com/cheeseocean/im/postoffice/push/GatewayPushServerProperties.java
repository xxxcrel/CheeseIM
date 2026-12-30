package com.cheeseocean.im.postoffice.push;

import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * postoffice 内部直连推流服务端配置（接收 postmaster 在线投递与对等网关跨节点踢线帧）。
 *
 * @author xxxcrel
 */
@Data
@ToString(exclude = "authToken")
@Component
@ConfigurationProperties(prefix = "cheeseim.postoffice.direct-push")
public class GatewayPushServerProperties {

    private boolean enabled = true;
    private String host = "0.0.0.0";
    private String advertiseHost = "";
    private int port = 5149;
    private String authToken = "";
    /** 集群模式强制校验非空直连推流鉴权令牌，防止内网 :5149 端口无鉴权暴露。 */
    private boolean requireAuthToken = false;
    private int maxFrameBytes = 4 * 1024 * 1024;
    private int workerThreads = Math.max(4, Runtime.getRuntime().availableProcessors());
    /** 控制指令（跨节点踢线）并发工作线程数。 */
    private int controlWorkerThreads = Math.max(4, Runtime.getRuntime().availableProcessors());
    private int workerQueueCapacity = 65536;
    private long endpointTtlSeconds = 60L;
    private long heartbeatIntervalMs = 20_000L;

    public int getMaxFrameBytes() {
        return Math.max(64 * 1024, maxFrameBytes);
    }

    public int getWorkerThreads() {
        return Math.max(2, workerThreads);
    }

    public int getControlWorkerThreads() {
        return Math.max(2, controlWorkerThreads);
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
