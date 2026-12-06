package com.cheeseocean.im.common.api.dto.route;

import lombok.Data;

import java.io.Serializable;

@Data
public class RouteSnapshot implements Serializable {

    private static final long serialVersionUID = 1L;
    /** 当前节点支持全局 login lease generation。 */
    public static final int LOGIN_LEASE_VERSION_1 = 1;

    private String userId;
    private String connectionId;
    private String sessionId;
    private String deviceId;
    /**
     * 稳定客户端平台 code，供跨节点多端登录策略判定；旧路由缺失时为 null。
     */
    private Integer platformId;
    private Integer loginLeaseVersion;
    private Long loginLeaseGeneration;
    private String gatewayNode;
    private Long connectedAt;
    private Long heartbeatAt;
}
