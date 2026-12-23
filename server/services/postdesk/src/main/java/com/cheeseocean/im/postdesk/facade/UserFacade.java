package com.cheeseocean.im.postdesk.facade;

import com.cheeseocean.im.postdesk.exception.ApiAuthenticationException;
import com.cheeseocean.im.postdesk.model.request.UpdateUserProfileRequest;
import com.cheeseocean.im.postdesk.model.request.UpdateUserSettingsRequest;
import com.cheeseocean.im.postdesk.model.response.UserProfileResponse;
import com.cheeseocean.im.postdesk.model.response.UserSettingsResponse;
import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.api.dto.user.UpdateUserInfoRequest;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.user.UserInfoService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 用户资料与全局设置 HTTP facade。
 *
 * @author xxxcrel
 */
@Service
@RequiredArgsConstructor
public class UserFacade {

    private static final int MAX_BATCH_PROFILE_IDS = 100;

    private final UserInfoService userInfoService;

    /** 查询当前登录用户的公开基础资料（未注册时降级返回 userId）。 */
    public UserProfileResponse getCurrentUserProfile(SessionPrincipal session) {
        String userId = session.getUserId();
        User user = userInfoService.getUserInfo(userId);
        if (user == null) {
            UserProfileResponse fallback = new UserProfileResponse();
            fallback.setUserId(userId);
            fallback.setNickname(userId);
            fallback.setAvatarUrl("");
            return fallback;
        }
        return toProfileResponse(user);
    }

    /** 当前登录用户自助更新昵称与头像并返回最新公开资料。 */
    public UserProfileResponse updateCurrentUserProfile(SessionPrincipal session, UpdateUserProfileRequest request) {
        if (session == null || session.getUserId() == null || session.getUserId().isBlank()) {
            throw new ApiAuthenticationException(ErrorCode.TOKEN_INVALID, "session invalid");
        }
        if (request == null || (request.getNickname() == null && request.getAvatarUrl() == null)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        UpdateUserInfoRequest update = new UpdateUserInfoRequest();
        if (request.getNickname() != null) {
            String nickname = request.getNickname().trim();
            if (nickname.isEmpty()) {
                throw new BusinessException(ErrorCode.INVALID_PARAM);
            }
            update.setNickname(nickname);
        }
        if (request.getAvatarUrl() != null) {
            update.setFaceUrl(request.getAvatarUrl().trim());
        }
        userInfoService.updateUserInfo(session.getUserId(), update);
        return getCurrentUserProfile(session);
    }

    /** 批量查询指定用户列表的公开基础资料，最多单次返回 100 条。 */
    public List<UserProfileResponse> getUserProfiles(List<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        Set<String> cleaned = new LinkedHashSet<>();
        for (String raw : userIds) {
            if (raw != null && !raw.isBlank()) {
                cleaned.add(raw.trim());
                if (cleaned.size() >= MAX_BATCH_PROFILE_IDS) {
                    break;
                }
            }
        }
        if (cleaned.isEmpty()) {
            return List.of();
        }
        List<User> users = userInfoService.getUsersInfo(new ArrayList<>(cleaned));
        if (users == null || users.isEmpty()) {
            return List.of();
        }
        return users.stream()
                .filter(user -> user != null && user.getUserId() != null && !user.getUserId().isBlank())
                .map(this::toProfileResponse)
                .toList();
    }

    public UserSettingsResponse getUserSettings(SessionPrincipal session) {
        UserSettingsResponse response = new UserSettingsResponse();
        response.setReceiveOpt(userInfoService.getReceiveOptions(session.getUserId()));
        return response;
    }

    public void updateUserSettings(SessionPrincipal session, UpdateUserSettingsRequest request) {
        if (session == null || session.getUserId() == null || session.getUserId().isBlank()) {
            throw new ApiAuthenticationException(ErrorCode.TOKEN_INVALID, "session invalid");
        }
        if (request == null || request.getReceiveOpt() == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        ReceiveOption option;
        try {
            option = ReceiveOption.fromCode(request.getReceiveOpt());
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        try {
            userInfoService.updateReceiveOptions(session.getUserId(), option.getCode());
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
    }

    private UserProfileResponse toProfileResponse(User user) {
        UserProfileResponse response = new UserProfileResponse();
        response.setUserId(user.getUserId());
        String nickname = user.getNickname();
        response.setNickname(nickname != null && !nickname.isBlank() ? nickname : user.getUserId());
        response.setAvatarUrl(user.getAvatarUrl() == null ? "" : user.getAvatarUrl());
        return response;
    }
}
