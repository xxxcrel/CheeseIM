package com.cheeseocean.im.common.api.group;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 群写扩散成员页的接收授权结果。
 *
 * @author xxxcrel
 */
@Data
@NoArgsConstructor
public class GroupFanoutReceivePermissionResult implements Serializable {

    /** 校验时直接读取的当前成员版本，群不可用或未建立版本时为 0。 */
    private long currentMembershipVersion;
    /** 获准接收的成员 ID，保持页内顺序。 */
    private List<String> authorizedMemberIds = new ArrayList<>();

    public GroupFanoutReceivePermissionResult(long currentMembershipVersion, List<String> authorizedMemberIds) {
        this.currentMembershipVersion = currentMembershipVersion;
        this.authorizedMemberIds = new ArrayList<>(authorizedMemberIds);
    }
}
