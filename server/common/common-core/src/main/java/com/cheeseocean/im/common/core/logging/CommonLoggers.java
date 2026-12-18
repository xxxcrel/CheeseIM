package com.cheeseocean.im.common.core.logging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 全局模块日志常量，每个邮局域服务对应 logback-spring.xml 中各自的文件 Appender：
 * <ul>
 *   <li>{@link #POSTDESK} → postdesk.log（HTTP 入口、鉴权、限流与 S2S 管理面）</li>
 *   <li>{@link #POSTBOOK} → postbook.log（用户、好友、黑名单、群、会话与实时权限）</li>
 *   <li>{@link #POSTDEPOT} → postdepot.log（对象存储适配器、上传下载授权与异步媒体处理）</li>
 *   <li>{@link #POSTOFFICE} → postoffice.log（TCP/WS 长连接网关、本地发送接入、在线路由）</li>
 *   <li>{@link #POSTMASTER} → postmaster.log（seq 分配、ingress 编排、历史读写）</li>
 *   <li>{@link #POSTMAN} → postman.log（纯内网在线投递与控制通知补偿）</li>
 *   <li>{@link #POSTBOX} → postbox.log（独立离线推送与五厂商适配）</li>
 * </ul>
 *
 * @author xxxcrel
 */
public final class CommonLoggers {

    /** 前台柜台模块：HTTP 入口、鉴权、幂等、限流与 S2S 管理面 */
    public static final Logger POSTDESK = LoggerFactory.getLogger("postdesk");

    /** 名录账簿模块：用户、好友、黑名单、群组、会话元数据与实时权限 */
    public static final Logger POSTBOOK = LoggerFactory.getLogger("postbook");

    /** 包裹仓模块：媒体上传下载授权、对象存储适配器与异步媒体处理 */
    public static final Logger POSTDEPOT = LoggerFactory.getLogger("postdepot");

    /** 接入网关模块：WebSocket / TCP 长连接管理、在线路由维护 */
    public static final Logger POSTOFFICE = LoggerFactory.getLogger("postoffice");

    /** 消息流转核心模块：seq 分配、ingress 处理、history 持久化、会话状态同步 */
    public static final Logger POSTMASTER = LoggerFactory.getLogger("postmaster");

    /** 在线投递模块：DELIVERY 直连推流与在线控制通知补偿 */
    public static final Logger POSTMAN = LoggerFactory.getLogger("postman");

    /** 离线信箱模块：OFFLINE_PUSH 消费、推送租约状态机与五厂商离线推送 */
    public static final Logger POSTBOX = LoggerFactory.getLogger("postbox");

    /** 运维控制面与节点代理模块：ops-agent / ops-center 生命周期、动态配置与审计 */
    public static final Logger OPS = LoggerFactory.getLogger("ops");

    private CommonLoggers() {
    }
}
