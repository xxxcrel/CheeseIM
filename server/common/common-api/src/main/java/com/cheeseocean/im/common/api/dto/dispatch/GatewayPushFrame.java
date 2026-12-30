package com.cheeseocean.im.common.api.dto.dispatch;

import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.GatewayPushFrameType;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;
import lombok.Data;

import java.io.Serializable;
import java.util.List;

/**
 * postmaster 与 postoffice 直连 Netty 通道的复用帧模型。
 *
 * <p>通过 requestId 在单条持久 TCP 连接上多路复用并发请求与响应，支持单条与批量投递合帧。</p>
 *
 * @author xxxcrel
 */
@Data
public class GatewayPushFrame implements Serializable {

    private static final long serialVersionUID = 1L;

    private long requestId;
    private int frameType;
    private String authToken;
    private DispatchMessageReq deliveryReq;
    private List<DispatchMessageReq> deliveryBatch;
    private KickoffCommand kickoffCommand;
    private Integer statusCode;
    private String message;
    private List<BatchItemResult> batchResults;

    @Data
    public static class BatchItemResult implements Serializable {

        private static final long serialVersionUID = 1L;

        private Integer statusCode;
        private String message;

        public BatchItemResult() {
        }

        public BatchItemResult(GatewayPushStatus status, String message) {
            this.statusCode = status == null ? null : status.getCode();
            this.message = message;
        }
    }

    public static GatewayPushFrame deliveryRequest(long requestId, String authToken, DispatchMessageReq req) {
        GatewayPushFrame frame = new GatewayPushFrame();
        frame.setRequestId(requestId);
        frame.setFrameType(GatewayPushFrameType.DELIVERY_REQ.getCode());
        frame.setAuthToken(authToken);
        frame.setDeliveryReq(req);
        return frame;
    }

    public static GatewayPushFrame deliveryBatchRequest(
            long requestId,
            String authToken,
            List<DispatchMessageReq> requests) {
        GatewayPushFrame frame = new GatewayPushFrame();
        frame.setRequestId(requestId);
        frame.setFrameType(GatewayPushFrameType.DELIVERY_BATCH_REQ.getCode());
        frame.setAuthToken(authToken);
        frame.setDeliveryBatch(requests);
        return frame;
    }

    public static GatewayPushFrame deliveryBatchResponse(
            long requestId,
            List<BatchItemResult> results) {
        GatewayPushFrame frame = new GatewayPushFrame();
        frame.setRequestId(requestId);
        frame.setFrameType(GatewayPushFrameType.DELIVERY_BATCH_RESP.getCode());
        frame.setStatusCode(GatewayPushStatus.DELIVERED.getCode());
        frame.setBatchResults(results);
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
}
