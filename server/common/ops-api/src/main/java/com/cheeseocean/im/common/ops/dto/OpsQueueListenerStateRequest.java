package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 队列监听器暂停/恢复目标态请求（{@code PUT /ops/queue/listeners/{id}/state}）。
 *
 * @author xxxcrel
 */
@Data
public class OpsQueueListenerStateRequest implements Serializable {

    private static final long serialVersionUID = 1L;

    private boolean paused;
    private String reason;
}
