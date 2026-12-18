package com.cheeseocean.im.opscenter;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code ops-center} 控制面配置属性。
 *
 * @author xxxcrel
 */
@Data
@ConfigurationProperties(prefix = "cheeseim.ops.center")
public class OpsCenterProperties {

    /** 是否启用 Consul cheeseim-node 动态目录发现 */
    private boolean consulEnabled = false;

    /** Consul HTTP 地址 */
    private String consulUrl = "http://127.0.0.1:8500";

    /** Prometheus HTTP API 地址 */
    private String prometheusUrl = "http://127.0.0.1:9090";

    /** 外部 Grafana 控制台快捷外链 */
    private String grafanaUrl = "http://127.0.0.1:3000";

    /** 外部 Kafka UI 快捷外链 */
    private String kafkaUiUrl = "http://127.0.0.1:8080";

    /** 外部 Consul UI 快捷外链 */
    private String consulUiUrl = "http://127.0.0.1:8500/ui";

    /** 请求业务节点 /ops/** 端点的超时毫秒数 */
    private long agentTimeoutMs = 2000L;

    /** all-in-one 或无 Consul 环境下的静态目标节点清单 */
    private List<StaticNode> staticNodes = new ArrayList<>();

    @Data
    public static class StaticNode {

        private String nodeId;
        private String module = "all";
        private String host = "127.0.0.1";
        private int port = 19079;
    }
}
