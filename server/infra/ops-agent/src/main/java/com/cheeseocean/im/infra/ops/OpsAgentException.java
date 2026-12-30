package com.cheeseocean.im.infra.ops;

/**
 * {@code ops-agent} 端点业务异常，统一承载 HTTP 状态码与可安全返回给运维控制面的错误说明。
 *
 * @author xxxcrel
 */
public class OpsAgentException extends RuntimeException {

    private final int statusCode;

    public OpsAgentException(int statusCode, String message) {
        super(message);
        this.statusCode = statusCode;
    }

    public OpsAgentException(int statusCode, String message, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
    }

    public int getStatusCode() {
        return statusCode;
    }
}
