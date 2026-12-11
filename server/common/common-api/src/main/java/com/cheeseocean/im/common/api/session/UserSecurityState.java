package com.cheeseocean.im.common.api.session;

import lombok.Data;

import java.io.Serializable;

/**
 * 用户级安全状态。
 *
 * <p>{@code banned} 与 {@code revokedBeforeMs} 同步至 Redis {@code TokenRevocationStore}，
 * 供无状态 HS256 IM Token 本地验签后校验封禁与全端吊销水位；{@code tokenVersion} 保留为单调安全版本号。</p>
 *
 * @author xxxcrel
 */
@Data
public class UserSecurityState implements Serializable {

    private String userId;
    private long tokenVersion = 1L;
    private boolean banned;
    /** 早于该毫秒时间戳签发的 IM Token 一律视为已撤销。 */
    private long revokedBeforeMs;
    private long updatedAt;
}
