package com.cheeseocean.im.postoffice.kickoff;

import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;

/**
 * 本节点踢线命令执行器，统一处理 connection / device / session / user 四个粒度的断连逻辑。
 *
 * @author xxxcrel
 */
public final class LocalKickoffExecutor {

    private LocalKickoffExecutor() {
    }

    public static void execute(ConnectionManager connectionManager, KickoffCommand command) {
        if (connectionManager == null || command == null) {
            return;
        }
        if (hasText(command.getConnectionId())) {
            connectionManager.kickConnectionById(
                    command.getConnectionId(),
                    command.getLoginLeaseGeneration(),
                    command.getReason());
        } else if (hasText(command.getDeviceId()) && hasText(command.getUserId())) {
            connectionManager.kickDeviceConnections(command.getUserId(), command.getDeviceId(), command.getReason());
        } else if (hasText(command.getSessionId())) {
            connectionManager.kickSessionConnections(command.getSessionId(), command.getReason());
        } else if (hasText(command.getUserId())) {
            connectionManager.kickUserConnections(command.getUserId(), command.getReason());
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
