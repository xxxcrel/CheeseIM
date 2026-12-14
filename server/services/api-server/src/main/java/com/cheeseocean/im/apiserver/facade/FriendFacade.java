package com.cheeseocean.im.apiserver.facade;

import com.cheeseocean.im.apiserver.model.request.HandleFriendRequestRequest;
import com.cheeseocean.im.apiserver.model.request.SendFriendRequestRequest;
import com.cheeseocean.im.apiserver.model.response.FriendRequestResponse;
import com.cheeseocean.im.apiserver.model.response.FriendshipResponse;
import com.cheeseocean.im.common.api.business.domain.FriendRequest;
import com.cheeseocean.im.common.api.business.domain.Friendship;
import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.api.friend.FriendRelationService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.user.UserInfoService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 好友关系 HTTP facade，负责好友列表与申请流转，并在好友未设备注时回填对端用户昵称。
 *
 * @author xxxcrel
 */
@Service
public class FriendFacade {

    private final FriendRelationService friendRelationService;
    private final UserInfoService userInfoService;

    public FriendFacade(FriendRelationService friendRelationService, UserInfoService userInfoService) {
        this.friendRelationService = friendRelationService;
        this.userInfoService = userInfoService;
    }

    public List<FriendshipResponse> listFriends(SessionPrincipal session) {
        List<Friendship> friendships = friendRelationService.listFriends(session.getUserId());
        if (friendships == null || friendships.isEmpty()) {
            return List.of();
        }
        Map<String, String> nicknames = resolveFriendNicknames(friendships);
        return friendships.stream()
                .map(friendship -> toResponse(friendship, nicknames))
                .toList();
    }

    public List<FriendRequestResponse> listIncomingRequests(SessionPrincipal session) {
        return friendRelationService.listIncomingRequests(session.getUserId()).stream().map(this::toResponse).toList();
    }

    public List<FriendRequestResponse> listOutgoingRequests(SessionPrincipal session) {
        return friendRelationService.listOutgoingRequests(session.getUserId()).stream().map(this::toResponse).toList();
    }

    public FriendRequestResponse sendFriendRequest(SessionPrincipal session, SendFriendRequestRequest request) {
        return toResponse(friendRelationService.sendFriendRequest(
                session.getUserId(),
                request.getFriendUserId(),
                request.getRequestMessage()
        ));
    }

    public FriendshipResponse acceptFriendRequest(SessionPrincipal session, HandleFriendRequestRequest request) {
        Friendship friendship = friendRelationService.acceptFriendRequest(session.getUserId(), request.getFriendUserId());
        Map<String, String> nicknames = friendship == null ? Map.of() : resolveFriendNicknames(List.of(friendship));
        return toResponse(friendship, nicknames);
    }

    public FriendRequestResponse rejectFriendRequest(SessionPrincipal session, HandleFriendRequestRequest request) {
        return toResponse(friendRelationService.rejectFriendRequest(session.getUserId(), request.getFriendUserId()));
    }

    public FriendRequestResponse cancelFriendRequest(SessionPrincipal session, HandleFriendRequestRequest request) {
        return toResponse(friendRelationService.cancelFriendRequest(session.getUserId(), request.getFriendUserId()));
    }

    private Map<String, String> resolveFriendNicknames(List<Friendship> friendships) {
        if (userInfoService == null || friendships == null || friendships.isEmpty()) {
            return Map.of();
        }
        Set<String> friendIds = new LinkedHashSet<>();
        for (Friendship friendship : friendships) {
            if (friendship == null) {
                continue;
            }
            if ((friendship.getRemark() == null || friendship.getRemark().isBlank())
                    && friendship.getFriendId() != null && !friendship.getFriendId().isBlank()) {
                friendIds.add(friendship.getFriendId());
            }
        }
        if (friendIds.isEmpty()) {
            return Map.of();
        }
        try {
            List<String> friendIdList = new ArrayList<>(friendIds);
            Map<String, String> nicknames = new HashMap<>(friendIdList.size());
            for (int offset = 0; offset < friendIdList.size(); offset += 200) {
                List<String> chunk = friendIdList.subList(offset, Math.min(offset + 200, friendIdList.size()));
                List<User> users = userInfoService.getUsersInfo(new ArrayList<>(chunk));
                if (users == null || users.isEmpty()) {
                    continue;
                }
                for (User user : users) {
                    if (user != null && user.getUserId() != null
                            && user.getNickname() != null && !user.getNickname().isBlank()) {
                        nicknames.put(user.getUserId(), user.getNickname());
                    }
                }
            }
            return nicknames;
        } catch (Exception ignored) {
            // 用户资料查询异常时降级保留原 remark/friendId，避免好友列表整体失败。
            return Map.of();
        }
    }

    private FriendshipResponse toResponse(Friendship friendship, Map<String, String> nicknamesByUserId) {
        FriendshipResponse response = new FriendshipResponse();
        response.setId(friendship.getId());
        response.setUserId(friendship.getUserId());
        response.setFriendId(friendship.getFriendId());
        String remark = friendship.getRemark();
        if (remark == null || remark.isBlank()) {
            remark = nicknamesByUserId.get(friendship.getFriendId());
        }
        response.setRemark(remark);
        response.setAddSource(friendship.getAddSource());
        response.setOperatorId(friendship.getOperatorId());
        response.setPinned(friendship.isPinned());
        response.setEx(friendship.getEx());
        response.setCreatedAt(friendship.getCreatedAt());
        return response;
    }

    private FriendRequestResponse toResponse(FriendRequest request) {
        FriendRequestResponse response = new FriendRequestResponse();
        response.setFromUserId(request.getFromUserId());
        response.setToUserId(request.getToUserId());
        response.setReqMsg(request.getReqMsg());
        response.setHandleResult(request.getHandleResult().getCode());
        response.setHandleMsg(request.getHandleMsg());
        response.setHandlerUserId(request.getHandlerUserId());
        response.setHandleTime(request.getHandleTime());
        response.setEx(request.getEx());
        response.setCreateTime(request.getCreateTime());
        response.setUpdatedAt(request.getUpdatedAt());
        return response;
    }
}
