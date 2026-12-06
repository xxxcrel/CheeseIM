package com.cheeseocean.im.apiserver.facade;

import com.cheeseocean.im.apiserver.model.request.UpdateUserSettingsRequest;
import com.cheeseocean.im.apiserver.model.response.UserSettingsResponse;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.user.UserInfoService;
import org.springframework.stereotype.Service;

@Service
public class UserFacade {

    private final UserInfoService userInfoService;

    public UserFacade(UserInfoService userInfoService) {
        this.userInfoService = userInfoService;
    }

    public UserSettingsResponse getUserSettings(SessionPrincipal session) {
        UserSettingsResponse response = new UserSettingsResponse();
        response.setReceiveOpt(userInfoService.getReceiveOptions(session.getUserId()));
        return response;
    }

    public void updateUserSettings(SessionPrincipal session, UpdateUserSettingsRequest request) {
        if (session == null || session.getUserId() == null || session.getUserId().isBlank()) {
            throw new IllegalStateException("session invalid");
        }
        if (request == null || request.getReceiveOpt() == null) {
            throw new IllegalArgumentException("receiveOpt required");
        }
        ReceiveOption option = ReceiveOption.fromCode(request.getReceiveOpt());
        userInfoService.updateReceiveOptions(session.getUserId(), option.getCode());
    }
}
