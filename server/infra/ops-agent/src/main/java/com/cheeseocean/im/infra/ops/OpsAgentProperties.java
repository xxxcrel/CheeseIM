package com.cheeseocean.im.infra.ops;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 业务节点内嵌运维代理（{@code ops-agent}）配置项。
 *
 * @author xxxcrel
 */
@Data
@ConfigurationProperties(prefix = "cheeseim.ops.agent")
public class OpsAgentProperties {

    /** 是否启用 ops-agent 管理端点与身份装配 */
    private boolean enabled = true;

    /** 是否向 Consul 注册 cheeseim-node 存活目录（all-in-one 模式自动跳过） */
    private boolean consulRegisterEnabled = false;

    /** Consul Agent HTTP 地址 */
    private String consulUrl = "http://127.0.0.1:8500";

    /** 上报给 Consul 的节点管理地址（缺省取本机首个非回环内网 IP 或 127.0.0.1） */
    private String advertiseHost = "";

    /** Consul Liveness 健康检查间隔（秒） */
    private int checkIntervalSeconds = 10;

    /** Consul 异常注销宽限期（分钟） */
    private int deregisterCriticalAfterMinutes = 10;
}
