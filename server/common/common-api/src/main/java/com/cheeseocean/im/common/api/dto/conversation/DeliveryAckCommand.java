package com.cheeseocean.im.common.api.dto.conversation;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * 批量送达高水位确认命令项。
 *
 * @author xxxcrel
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DeliveryAckCommand implements Serializable {

    private static final long serialVersionUID = 1L;

    private String userId;
    private String deviceId;
    private String conversationId;
    private long maxDeliveredSeq;
    private String opId;
}
