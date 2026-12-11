package com.cheeseocean.im.common.api.dto.dispatch;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 在线投递调度请求载荷。
 *
 * @author xxxcrel
 */
@Data
public class DispatchMessageReq implements Serializable {

    private static final long serialVersionUID = 1L;

    private String userId;
    private List<String> connectionIds = new ArrayList<>();
    private DispatchPayload payload;

    public void setConnectionIds(List<String> connectionIds) {
        this.connectionIds = connectionIds == null ? new ArrayList<>() : new ArrayList<>(connectionIds);
    }
}
