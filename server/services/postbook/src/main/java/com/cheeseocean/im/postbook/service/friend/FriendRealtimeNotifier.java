package com.cheeseocean.im.postbook.service.friend;

import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.event.FriendRelationEvent;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.notification.NotificationSender;
import org.slf4j.Logger;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 好友关系变更实时控制通知发送器。
 *
 * @author xxxcrel
 */
@Component
public class FriendRealtimeNotifier {

    private static final Logger log = CommonLoggers.POSTBOOK;

    private final NotificationSender notificationSender;

    public FriendRealtimeNotifier(NotificationSender notificationSender) {
        this.notificationSender = notificationSender;
    }

    public void friendRequestCreated(String fromUserId, String toUserId, String remark) {
        notifyUsers(ContentType.FRIEND_REQUEST, fromUserId, toUserId);
    }

    public void friendRequestAccepted(String userId, String friendUserId) {
        notifyUsers(ContentType.FRIEND_REQUEST_ACCEPTED, userId, friendUserId);
    }

    public void friendRequestRejected(String userId, String friendUserId) {
        notifyUsers(ContentType.FRIEND_REQUEST_REJECTED, userId, friendUserId);
    }

    public void friendRequestCancelled(String userId, String friendUserId) {
        notifyUsers(ContentType.FRIEND_REQUEST_CANCELLED, userId, friendUserId);
    }

    public void blackAdded(String userId, String targetUserId) {
        notifyUsers(ContentType.ADDED_TO_BLACKLIST, userId, targetUserId);
    }

    public void blackDeleted(String userId, String targetUserId) {
        notifyUsers(ContentType.REMOVED_FROM_BLACKLIST, userId, targetUserId);
    }

    private void notifyUsers(ContentType contentType, String actorUserId, String targetUserId) {
        if (actorUserId == null || targetUserId == null) {
            return;
        }

        long now = System.currentTimeMillis();
        Set<String> targets = new LinkedHashSet<>();
        targets.add(actorUserId);
        targets.add(targetUserId);
        for (String recipientUserId : targets) {
            FriendRelationEvent event = buildEvent(recipientUserId, actorUserId, targetUserId, now);
            try {
                Map<String, String> attributes = new LinkedHashMap<>();
                attributes.put("notificationType", notificationTypeFor(contentType));
                attributes.put("actorUserId", actorUserId);
                attributes.put("peerUserId", event.getPeerUserId());
                notificationSender.sendToUser(
                        actorUserId,
                        recipientUserId,
                        contentType,
                        event,
                        attributes
                );
            } catch (RuntimeException ex) {
                log.warn(
                        "failed to send friend notification, notificationType={}, actorUserId={}, recipientUserId={}",
                        contentType,
                        actorUserId,
                        recipientUserId,
                        ex
                );
            }
        }
    }

    private String notificationTypeFor(ContentType contentType) {
        return switch (contentType) {
            case FRIEND_REQUEST -> "friend_request_created";
            case FRIEND_REQUEST_ACCEPTED -> "friend_request_accepted";
            case FRIEND_REQUEST_REJECTED -> "friend_request_rejected";
            case FRIEND_REQUEST_CANCELLED -> "friend_request_cancelled";
            case ADDED_TO_BLACKLIST -> "black_added";
            case REMOVED_FROM_BLACKLIST -> "black_deleted";
            default -> contentType.name().toLowerCase();
        };
    }

    private FriendRelationEvent buildEvent(
            String recipientUserId,
            String actorUserId,
            String targetUserId,
            long occurredAt) {
        FriendRelationEvent event = new FriendRelationEvent();
        event.setRecipientUserId(recipientUserId);
        event.setActorUserId(actorUserId);
        event.setPeerUserId(recipientUserId.equals(actorUserId) ? targetUserId : actorUserId);
        event.setOccurredAt(occurredAt);
        return event;
    }
}
