package com.cheeseocean.im.postdesk.controller;

import com.cheeseocean.im.postdesk.facade.UserFacade;
import com.cheeseocean.im.postdesk.model.request.BatchUserProfilesRequest;
import com.cheeseocean.im.postdesk.model.request.UpdateUserProfileRequest;
import com.cheeseocean.im.postdesk.model.request.UpdateUserSettingsRequest;
import com.cheeseocean.im.postdesk.model.response.UserProfileResponse;
import com.cheeseocean.im.postdesk.model.response.UserSettingsResponse;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 用户资料与设置 HTTP 接口控制器。
 *
 * @author xxxcrel
 */
@RestController
@RequestMapping("/api/im/user")
public class UserController {

    private final UserFacade userFacade;

    public UserController(UserFacade userFacade) {
        this.userFacade = userFacade;
    }

    /** 查询当前登录用户基础资料。 */
    @GetMapping("/profile")
    public UserProfileResponse getProfile(SessionPrincipal session) {
        return userFacade.getCurrentUserProfile(session);
    }

    /** 当前登录用户更新个人昵称或头像。 */
    @PutMapping("/profile")
    public UserProfileResponse updateProfile(
            SessionPrincipal session,
            @RequestBody @Valid UpdateUserProfileRequest request) {
        return userFacade.updateCurrentUserProfile(session, request);
    }

    /** 批量查询用户公开基础资料（用于群成员昵称与单聊对端资料刷新）。 */
    @PostMapping("/profiles")
    public List<UserProfileResponse> getProfiles(
            SessionPrincipal session,
            @RequestBody(required = false) BatchUserProfilesRequest request) {
        return userFacade.getUserProfiles(request == null ? List.of() : request.getUserIds());
    }

    @GetMapping("/settings")
    public UserSettingsResponse getSettings(SessionPrincipal session) {
        return userFacade.getUserSettings(session);
    }

    @PutMapping("/settings")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void updateSettings(
            SessionPrincipal session,
            @RequestBody @Valid UpdateUserSettingsRequest request) {
        userFacade.updateUserSettings(session, request);
    }
}
