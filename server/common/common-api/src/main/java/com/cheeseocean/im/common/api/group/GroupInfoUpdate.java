package com.cheeseocean.im.common.api.group;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 群基础资料更新请求对象，字段为 null 表示保持原值不变。
 *
 * @author xxxcrel
 */
@Data
public class GroupInfoUpdate implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /** 群名称 */
    private String groupName;
    /** 群公告 */
    private String notification;
    /** 群简介 */
    private String introduction;
    /** 群头像 URL 或 media: 引用 */
    private String avatarUrl;
}
