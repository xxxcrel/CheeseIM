package com.cheeseocean.im.common.api.connection;

import com.cheeseocean.im.common.api.dto.user.KickoffCommand;

public interface KickoffCommandService {

    void kickoffBySession(KickoffCommand command);

    void kickoffByUser(KickoffCommand command);

    void kickoffByDevice(KickoffCommand command);
}
