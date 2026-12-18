package com.cheeseocean.im.common.core.node;

import com.cheeseocean.im.common.api.enums.OpsModuleEnum;

/**
 * 业务节点静态身份快照，进程存活期内恒定不变。
 *
 * @author xxxcrel
 */
public record NodeIdentity(
        String nodeId,
        OpsModuleEnum module,
        String clusterId,
        String version,
        String gitSha,
        long startedAtMs) {
}
