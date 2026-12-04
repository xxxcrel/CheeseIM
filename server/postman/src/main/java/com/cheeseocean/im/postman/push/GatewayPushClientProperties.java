package com.cheeseocean.im.postman.push;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * postman 直连推流客户端配置。
 */
@Component
@ConfigurationProperties(prefix = "cheeseim.postman.direct-push")
public class GatewayPushClientProperties {

    private boolean enabled = false;
    private String authToken = "";
    private int ioThreads = Math.max(2, Runtime.getRuntime().availableProcessors());
    private long requestTimeoutMs = 150L;
    private int connectTimeoutMs = 500;
    private int maxFrameBytes = 4 * 1024 * 1024;
    private int maxInFlightPerNode = 4096;
    private long endpointCacheTtlMs = 10_000L;
    private int circuitBreakerFailureThreshold = 5;
    private long circuitBreakerOpenMs = 10_000L;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getAuthToken() {
        return authToken;
    }

    public void setAuthToken(String authToken) {
        this.authToken = authToken;
    }

    public int getIoThreads() {
        return Math.max(1, ioThreads);
    }

    public void setIoThreads(int ioThreads) {
        this.ioThreads = ioThreads;
    }

    public long getRequestTimeoutMs() {
        return Math.max(20L, requestTimeoutMs);
    }

    public void setRequestTimeoutMs(long requestTimeoutMs) {
        this.requestTimeoutMs = requestTimeoutMs;
    }

    public int getConnectTimeoutMs() {
        return Math.max(100, connectTimeoutMs);
    }

    public void setConnectTimeoutMs(int connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public int getMaxFrameBytes() {
        return Math.max(64 * 1024, maxFrameBytes);
    }

    public void setMaxFrameBytes(int maxFrameBytes) {
        this.maxFrameBytes = maxFrameBytes;
    }

    public int getMaxInFlightPerNode() {
        return Math.max(64, maxInFlightPerNode);
    }

    public void setMaxInFlightPerNode(int maxInFlightPerNode) {
        this.maxInFlightPerNode = maxInFlightPerNode;
    }

    public long getEndpointCacheTtlMs() {
        return Math.max(1_000L, endpointCacheTtlMs);
    }

    public void setEndpointCacheTtlMs(long endpointCacheTtlMs) {
        this.endpointCacheTtlMs = endpointCacheTtlMs;
    }

    public int getCircuitBreakerFailureThreshold() {
        return Math.max(1, circuitBreakerFailureThreshold);
    }

    public void setCircuitBreakerFailureThreshold(int circuitBreakerFailureThreshold) {
        this.circuitBreakerFailureThreshold = circuitBreakerFailureThreshold;
    }

    public long getCircuitBreakerOpenMs() {
        return Math.max(1_000L, circuitBreakerOpenMs);
    }

    public void setCircuitBreakerOpenMs(long circuitBreakerOpenMs) {
        this.circuitBreakerOpenMs = circuitBreakerOpenMs;
    }
}
