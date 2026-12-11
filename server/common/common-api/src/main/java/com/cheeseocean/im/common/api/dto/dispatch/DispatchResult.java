package com.cheeseocean.im.common.api.dto.dispatch;

import lombok.Data;

import java.io.Serializable;

/**
 * 单条或单连接在线投递执行结果。
 *
 * @author xxxcrel
 */
@Data
public class DispatchResult implements Serializable {

    private static final long serialVersionUID = 1L;

    private String connectionId;
    private boolean success;
    private String code;
    private String message;

    public DispatchResult() {
    }

    public DispatchResult(String connectionId, boolean success, String code, String message) {
        this.connectionId = connectionId;
        this.success = success;
        this.code = code;
        this.message = message;
    }
}
