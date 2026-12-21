package com.cheeseocean.im.common.api.dto.conversation;

import lombok.Data;

import java.io.Serializable;
import java.util.List;

/**
 * 群成员消息可见版本区间，采用半开区间 {@code [joinedVersion, leftVersionExclusive)}。
 *
 * <p>同一用户多次退群再入群会持有多个不相交区间，历史读取、未读统计与最大可见水位计算
 * 均按该区间集合过滤，防止跨过离群期或越权读取入群前历史。</p>
 *
 * @author xxxcrel
 */
@Data
public class MemberVersionRange implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 入群起始成员版本（包含），必须大于 0。 */
    private long joinedVersion;
    /** 离群终止成员版本（不包含）；{@link Long#MAX_VALUE} 表示当前仍在群的开放区间。 */
    private long leftVersionExclusive;

    public MemberVersionRange() {
    }

    public MemberVersionRange(long joinedVersion, long leftVersionExclusive) {
        this.joinedVersion = joinedVersion;
        this.leftVersionExclusive = leftVersionExclusive;
    }

    /** 判断指定消息成员版本是否落入当前可见区间。 */
    public boolean contains(long membershipVersion) {
        return membershipVersion > 0L
                && joinedVersion > 0L
                && leftVersionExclusive > joinedVersion
                && membershipVersion >= joinedVersion
                && membershipVersion < leftVersionExclusive;
    }

    /** 判断区间集合是否覆盖给定成员版本（集合为空时 fail-closed 返回 {@code false}）。 */
    public static boolean anyContains(List<MemberVersionRange> ranges, long membershipVersion) {
        if (ranges == null || ranges.isEmpty() || membershipVersion <= 0L) {
            return false;
        }
        for (MemberVersionRange range : ranges) {
            if (range != null && range.contains(membershipVersion)) {
                return true;
            }
        }
        return false;
    }

    /** 判断区间集合是否连续覆盖自基线版本 1 起的全部消息版本（当前仍在群且从首版起未离群）。 */
    public static boolean coversAllVersions(List<MemberVersionRange> ranges) {
        if (ranges == null || ranges.isEmpty()) {
            return false;
        }
        for (MemberVersionRange range : ranges) {
            if (range != null
                    && range.getJoinedVersion() > 0L
                    && range.getJoinedVersion() <= 1L
                    && range.getLeftVersionExclusive() == Long.MAX_VALUE) {
                return true;
            }
        }
        return false;
    }
}
