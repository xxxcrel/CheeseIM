package com.cheeseocean.im.postdesk.model.request;

import lombok.Data;

/**
 * 群成员禁言 / 解除禁言请求体。
 *
 * <p>优先使用 {@code muteEndTime}（毫秒时间戳）；若未传则按 {@code muteSeconds} 相对当前时间计算。
 * 二者均为 null 或 <= 0 表示解除禁言。</p>
 *
 * @author xxxcrel
 */
@Data
public class MuteGroupMemberRequest {

    /** 禁言时长（秒），<= 0 表示解除禁言 */
    private Long muteSeconds;

    /** 禁言截止时间戳（毫秒），<= 0 表示解除禁言 */
    private Long muteEndTime;
}
