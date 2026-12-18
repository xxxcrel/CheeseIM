package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 运维写操作审计记录 DTO。
 *
 * @author xxxcrel
 */
@Data
public class OpsAuditLogDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    private String auditId;
    private String operatorName;
    private String capability;
    private String targetType;
    private String targetId;
    private String paramsJson;
    private String reason;
    private int status;
    private String errorMessage;
    private long createdAt;
    private Long completedAt;
}
