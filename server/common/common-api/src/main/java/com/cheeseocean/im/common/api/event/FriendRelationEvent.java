package com.cheeseocean.im.common.api.event;

import lombok.Data;

import java.io.Serializable;

/**
 * 好友关系变更领域事件。
 *
 * @author xxxcrel
 */
@Data
public class FriendRelationEvent implements Serializable {

    private String recipientUserId;
    private String actorUserId;
    private String peerUserId;
    private Long occurredAt;
}
