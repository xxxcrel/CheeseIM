package com.cheeseocean.im.common.api.dto.message;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import lombok.Data;

import java.io.Serializable;

/**
 * 发送消息受理结果响应。
 *
 * @author xxxcrel
 */
@Data
public class SendMessageResp implements Serializable {

    private static final long serialVersionUID = 1L;

    private boolean accepted;
    private String clientMsgId;
    private String serverMsgId;
    /** broker 确认接收的服务端时间，不代表接收设备送达。 */
    private long acceptedAt;
    /** 拒绝时返回稳定非零 {@link ErrorCode} 数字码；成功为 0。 */
    private int errorCode;

    /**
     * 创建受理成功结果。
     */
    public static SendMessageResp accepted(String clientMsgId, String serverMsgId, long acceptedAt) {
        SendMessageResp resp = new SendMessageResp();
        resp.setAccepted(true);
        resp.setClientMsgId(clientMsgId);
        resp.setServerMsgId(serverMsgId);
        resp.setAcceptedAt(acceptedAt);
        resp.setErrorCode(ErrorCode.SUCCESS.getCode());
        return resp;
    }

    /**
     * 创建类型化拒绝结果，仅接受非零 {@link ErrorCode}。
     */
    public static SendMessageResp rejected(ErrorCode errorCode) {
        return rejected(errorCode, null);
    }

    /**
     * 创建携带客户端消息标识的类型化拒绝结果，仅接受非零 {@link ErrorCode}。
     */
    public static SendMessageResp rejected(ErrorCode errorCode, String clientMsgId) {
        if (errorCode == null || errorCode.getCode() == 0) {
            throw new IllegalArgumentException("SendMessageResp rejection requires a non-zero ErrorCode");
        }
        SendMessageResp resp = new SendMessageResp();
        resp.setAccepted(false);
        resp.setClientMsgId(clientMsgId);
        resp.setServerMsgId(null);
        resp.setAcceptedAt(0L);
        resp.setErrorCode(errorCode.getCode());
        return resp;
    }
}
