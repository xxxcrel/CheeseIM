package com.cheeseocean.im.postdesk.model.response;

import lombok.Data;

/**
 * 群组完整资料及当前用户权限视图。
 *
 * @author xxxcrel
 */
@Data
public class GroupDetailResponse {

    private String groupId;
    private String groupName;
    private String avatarUrl;
    private String notification;
    private String introduction;
    private String creatorUserId;
    private String ownerUserId;
    private int status;
    private int groupType;
    private long memberCount;
    private int myRoleLevel;
    private long myMuteEndTime;
    private long notificationUpdateTime;
    private String notificationUserId;
    private long createTime;
}
