package com.cheeseocean.im.common.api.protocol;

import com.cheeseocean.im.common.api.enums.CommandType;
import lombok.Data;

import java.io.Serializable;

/**
 * 客户端上行协议统一信封模型。
 *
 * @author xxxcrel
 */
@Data
public class ClientEnvelope implements Serializable {

    private static final long serialVersionUID = 1L;

    private CommandType command;
    private String requestId;
    private byte[] body;

    /** 网关接收 CHAT_SEND 的服务端时间，不参与客户端协议序列化。 */
    private transient long gatewayRecvAtMs;

}
