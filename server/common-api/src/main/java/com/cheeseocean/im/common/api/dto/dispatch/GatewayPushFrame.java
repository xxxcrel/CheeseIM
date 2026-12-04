package com.cheeseocean.im.common.api.dto.dispatch;

import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.GatewayPushFrameType;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;

import java.io.Serializable;

/**
 * postman 与 postoffice 直连 Netty 通道的复用帧模型。
 *
 * <p>通过 requestId 在单条持久 TCP 连接上多路复用并发请求与响应。</p>
 */
public class GatewayPushFrame implements Serializable {
    private static final long serialVersionUID = 1L;

    private long requestId;
    private int frameType;
    private String authToken;
    private DispatchMessageReq deliveryReq;
    private KickoffCommand kickoffCommand;
    private Integer statusCode;
    private String message;

    public static GatewayPushFrame deliveryRequest(long requestId, String authToken, DispatchMessageReq req) {
        GatewayPushFrame frame = new GatewayPushFrame();
        frame.setRequestId(requestId);
        frame.setFrameType(GatewayPushFrameType.DELIVERY_REQ.getCode());
        frame.setAuthToken(authToken);
        frame.setDeliveryReq(req);
        return frame;
    }

    public static GatewayPushFrame kickoffRequest(long requestId, String authToken, KickoffCommand command) {
        GatewayPushFrame frame = new GatewayPushFrame();
        frame.setRequestId(requestId);
        frame.setFrameType(GatewayPushFrameType.KICKOFF_REQ.getCode());
        frame.setAuthToken(authToken);
        frame.setKickoffCommand(command);
        return frame;
    }

    public static GatewayPushFrame response(long requestId, GatewayPushStatus status, String message) {
        GatewayPushFrame frame = new GatewayPushFrame();
        frame.setRequestId(requestId);
        frame.setFrameType(GatewayPushFrameType.PUSH_RESP.getCode());
        frame.setStatusCode(status.getCode());
        frame.setMessage(message);
        return frame;
    }

    public static GatewayPushFrame ping(long requestId, String authToken) {
        GatewayPushFrame frame = new GatewayPushFrame();
        frame.setRequestId(requestId);
        frame.setFrameType(GatewayPushFrameType.PING.getCode());
        frame.setAuthToken(authToken);
        return frame;
    }

    public static GatewayPushFrame pong(long requestId) {
        GatewayPushFrame frame = new GatewayPushFrame();
        frame.setRequestId(requestId);
        frame.setFrameType(GatewayPushFrameType.PONG.getCode());
        return frame;
    }

    public long getRequestId() {
        return requestId;
    }

    public void setRequestId(long requestId) {
        this.requestId = requestId;
    }

    public int getFrameType() {
        return frameType;
    }

    public void setFrameType(int frameType) {
        this.frameType = frameType;
    }

    public String getAuthToken() {
        return authToken;
    }

    public void setAuthToken(String authToken) {
        this.authToken = authToken;
    }

    public DispatchMessageReq getDeliveryReq() {
        return deliveryReq;
    }

    public void setDeliveryReq(DispatchMessageReq deliveryReq) {
        this.deliveryReq = deliveryReq;
    }

    public KickoffCommand getKickoffCommand() {
        return kickoffCommand;
    }

    public void setKickoffCommand(KickoffCommand kickoffCommand) {
        this.kickoffCommand = kickoffCommand;
    }

    public Integer getStatusCode() {
        return statusCode;
    }

    public void setStatusCode(Integer statusCode) {
        this.statusCode = statusCode;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }
}
