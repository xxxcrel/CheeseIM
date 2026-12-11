package com.cheeseocean.im.common.api.dto.route;

import lombok.Data;

import java.io.Serializable;

/**
 * 用户在线连接路由快照，记录所属网关节点、设备与会话信息。
 *
 * @author xxxcrel
 */
@Data
public class RouteSnapshot implements Serializable {

    private static final long serialVersionUID = 1L;
    /** 标识路由节点支持全局登录租约代际校验的版本号。 */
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
