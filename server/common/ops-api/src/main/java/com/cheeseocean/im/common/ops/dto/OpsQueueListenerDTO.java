package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 进程内队列监听器状态 DTO（{@code GET /ops/queue/listeners}）。
 *
 * @author xxxcrel
 */
@Data
public class OpsQueueListenerDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    private String nodeId;
    private String listenerId;
    private String topic;
    private String backend;
    private boolean supportsPause;
    private boolean paused;
    private int inFlight;
}
