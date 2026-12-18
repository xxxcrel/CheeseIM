package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 业务节点监听端口描述（随 {@code GET /ops/node} 返回，用于拓扑图与多节点端口展示）。
 *
 * @author xxxcrel
 */
@Data
public class OpsListeningPortDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 所属逻辑服务模块（如 postdesk / postoffice / postmaster / all）。 */
    private String module;
    /** 实际监听端口号。 */
    private int port;
    /** 协议简称（如 HTTP / WS / TCP / PUSH / DUBBO / OPS）。 */
    private String protocol;
    /** 端口监听功能中文说明。 */
    private String purpose;

    public OpsListeningPortDTO() {
    }

    public OpsListeningPortDTO(String module, int port, String protocol, String purpose) {
        this.module = module;
        this.port = port;
        this.protocol = protocol;
        this.purpose = purpose;
    }
}
