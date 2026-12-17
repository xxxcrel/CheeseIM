package com.cheeseocean.im.postdesk.model.response;

import lombok.Data;

/**
 * 群成员详情响应（聚合用户公开资料、群昵称、角色与禁言截止时间）。
 *
 * @author xxxcrel
 */
@Data
public class GroupMemberResponse {

    private String groupId;
    private String userId;
    /** 群内展示名称（优先群昵称，缺失时回退用户昵称/userId） */
    private String displayName;
    /** 群内自定义昵称 */
    private String groupNickname;
    /** 用户全局昵称 */
    private String userNickname;
    /** 用户头像 URL 或 media: 引用 */
    private String avatarUrl;
    /** 角色码：1=普通成员，2=群主，3=管理员 */
    private int roleLevel;
    /** 禁言截止时间戳（毫秒），<=0 或早于当前时间表示未禁言 */
    private long muteEndTime;
    /** 入群时间戳（毫秒） */
    private long joinTime;
}
