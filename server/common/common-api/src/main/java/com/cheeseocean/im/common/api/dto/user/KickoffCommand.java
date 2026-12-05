package com.cheeseocean.im.common.api.dto.user;

import lombok.Data;

import java.io.Serializable;

@Data
public class KickoffCommand implements Serializable {

    private String userId;
    private String sessionId;
    private String deviceId;
    /**
     * 精确目标连接。存在时优先于 device/session/user，避免重连替换命令误踢新连接。
     */
    private String connectionId;
    /** 登录 lease generation；存在时必须与本地连接匹配后才能执行精确踢线。 */
    private Long loginLeaseGeneration;
    private String reason;
}
