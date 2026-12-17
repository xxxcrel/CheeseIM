package com.cheeseocean.im.postbook.service.group;

import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.notification.NotificationSender;
import org.slf4j.Logger;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 群生命周期变更实时控制通知发送器。
 *
 * <p>通过统一 {@link NotificationSender} 以 {@code ChatType.NOTIFICATION} 向群成员逐个投递
 * 轻量控制通知，单成员发送异常仅记录日志，不阻断其它成员投递或回滚主业务状态。</p>
 *
 * @author xxxcrel
 */
@Component
public class GroupRealtimeNotifier {

    private static final Logger log = CommonLoggers.POSTBOOK;
    private static final String SYSTEM_SENDER_ID = "system";

    private final NotificationSender notificationSender;

    public GroupRealtimeNotifier(NotificationSender notificationSender) {
        this.notificationSender = notificationSender;
    }

    /**
     * 群聊解散后向所有群成员发送实时解散通知。
     *
     * @param groupId       已解散群 ID
     * @param groupName     群名称（允许为空，缺失时退回 groupId）
     * @param memberUserIds 解散前群成员 ID 集合
     */
    public void groupDismissed(String groupId, String groupName, Collection<String> memberUserIds) {
        if (groupId == null || groupId.isBlank() || memberUserIds == null || memberUserIds.isEmpty()) {
            return;
        }
        String normalizedGroupId = groupId.trim();
        String resolvedGroupName = (groupName == null || groupName.isBlank()) ? normalizedGroupId : groupName.trim();
        long occurredAt = System.currentTimeMillis();

        Set<String> targets = new LinkedHashSet<>();
        for (String memberId : memberUserIds) {
            if (memberId != null && !memberId.isBlank()) {
                targets.add(memberId.trim());
            }
        }
        if (targets.isEmpty()) {
            return;
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("groupId", normalizedGroupId);
        payload.put("groupName", resolvedGroupName);
        payload.put("occurredAt", occurredAt);

        Map<String, String> attributes = new LinkedHashMap<>();
        attributes.put("notificationType", "group_dismissed");
        attributes.put("groupId", normalizedGroupId);
        attributes.put("groupName", resolvedGroupName);

        for (String recipientUserId : targets) {
            try {
                notificationSender.sendToUser(
                        SYSTEM_SENDER_ID,
                        recipientUserId,
                        ContentType.GROUP_DISMISSED,
                        payload,
                        attributes
                );
            } catch (RuntimeException ex) {
                log.warn(
                        "failed to send group dismissed notification, groupId={}, recipientUserId={}",
                        normalizedGroupId,
                        recipientUserId,
                        ex
                );
            }
        }
    }
}
