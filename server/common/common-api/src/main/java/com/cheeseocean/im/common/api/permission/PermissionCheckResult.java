package com.cheeseocean.im.common.api.permission;

import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import lombok.Data;

import java.io.Serializable;
import java.util.List;

/**
 * 会话权限校验的跨模块结果。
 *
 * @author xxxcrel
 */
@Data
public class PermissionCheckResult implements Serializable {

    private boolean allowed;
    private String code;
    private String message;
    /** 用户在当前会话的历史清空下界（{@code <= minSeq} 不可见）。 */
    private long minSeq;
    /** 群会话成员可见版本区间集合；非群会话为 {@code null}。 */
    private List<MemberVersionRange> visibleVersionRanges;

    public static PermissionCheckResult allow() {
        PermissionCheckResult result = new PermissionCheckResult();
        result.allowed = true;
        result.code = "OK";
        result.message = "allowed";
        return result;
    }

    public static PermissionCheckResult allow(long minSeq, List<MemberVersionRange> visibleVersionRanges) {
        PermissionCheckResult result = allow();
        result.minSeq = Math.max(0L, minSeq);
        result.visibleVersionRanges = visibleVersionRanges;
        return result;
    }

    public static PermissionCheckResult deny(String code, String message) {
        PermissionCheckResult result = new PermissionCheckResult();
        result.allowed = false;
        result.code = code;
        result.message = message;
        return result;
    }
}
