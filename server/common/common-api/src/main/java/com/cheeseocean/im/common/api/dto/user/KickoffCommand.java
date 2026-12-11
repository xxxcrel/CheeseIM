package com.cheeseocean.im.common.api.dto.user;

import lombok.Data;

import java.io.Serializable;

/**
 * 跨节点强制下线（kickoff）控制指令。
 *
 * @author xxxcrel
 */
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

    /** 构造按用户全端踢线命令。 */
    public static KickoffCommand forUser(String userId, String reason) {
        KickoffCommand command = new KickoffCommand();
        command.setUserId(userId);
        command.setReason(reason);
        return command;
    }

    /** 构造按用户指定设备踢线命令。 */
    public static KickoffCommand forDevice(String userId, String deviceId, String reason) {
        KickoffCommand command = new KickoffCommand();
        command.setUserId(userId);
        command.setDeviceId(deviceId);
        command.setReason(reason);
        return command;
    }

    /** 构造按会话 ID（Token jti）精确踢线命令。 */
    public static KickoffCommand forSession(String userId, String sessionId, String reason) {
        KickoffCommand command = new KickoffCommand();
        command.setUserId(userId);
        command.setSessionId(sessionId);
        command.setReason(reason);
        return command;
    }
}
