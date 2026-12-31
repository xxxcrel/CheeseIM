package com.cheeseocean.im.postbook.service.permission;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.friend.FriendRelationService;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.api.user.UserInfoService;
import com.cheeseocean.im.common.core.business.repository.BlacklistRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import lombok.RequiredArgsConstructor;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 消息发送权限聚合服务实现。
 *
 * <p>在 business 进程内聚合黑名单、用户全局接收选项与会话级接收选项查询，
 * 供发送管线（postoffice/postmaster）以单次 Dubbo 调用完成前置权限校验。</p>
 *
 * @author xxxcrel
 */
@Service
@DubboService
@RequiredArgsConstructor
public class MessageSendPermissionServiceImpl implements MessageSendPermissionService {

    /** 进程内黑名单批量查询协作者接口，兼容 JDK/CGLIB 代理与测试替身。 */
    public interface BatchBlacklistChecker {

        Map<BlacklistRepository.BlockPair, Boolean> isBlockedBatch(Collection<BlacklistRepository.BlockPair> pairs);
    }

    /** 进程内用户全局接收选项批量查询协作者接口，兼容 JDK/CGLIB 代理与测试替身。 */
    public interface BatchUserReceiveOptionReader {

        Map<String, Integer> getReceiveOptionsBatch(Collection<String> userIds);
    }

    /** 进程内会话级接收选项批量查询协作者接口，兼容 JDK/CGLIB 代理与测试替身。 */
    public interface BatchConversationReceiveOptionReader {

        Map<UserConversationRepository.ConversationKey, Integer> getReceiveOptionsBatch(
                Collection<UserConversationRepository.ConversationKey> keys);
    }

    private final FriendRelationService friendRelationService;
    private final UserInfoService userInfoService;
    private final ConversationService conversationService;

    @Override
    public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
        if (!isValidRequest(request)) {
            return blockedResult();
        }
        if (friendRelationService.isBlocked(request.getSenderId(), request.getReceiverId())) {
            return blockedResult();
        }
        int globalReceiveOption = userInfoService.getReceiveOptions(request.getReceiverId());
        int conversationReceiveOption = conversationService.getReceiveOption(
                request.getReceiverId(),
                request.getConversationId());
        return MessageSendPermissionResult.allow(globalReceiveOption, conversationReceiveOption);
    }

    @Override
    public List<MessageSendPermissionResult> checkBatch(List<MessageSendPermissionRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return new ArrayList<>();
        }
        if (requests.size() == 1) {
            List<MessageSendPermissionResult> single = new ArrayList<>(1);
            single.add(check(requests.get(0)));
            return single;
        }

        MessageSendPermissionResult[] results = new MessageSendPermissionResult[requests.size()];
        List<Integer> validIndices = new ArrayList<>(requests.size());
        LinkedHashSet<BlacklistRepository.BlockPair> blockPairs = new LinkedHashSet<>();
        for (int i = 0; i < requests.size(); i++) {
            MessageSendPermissionRequest req = requests.get(i);
            if (!isValidRequest(req)) {
                results[i] = blockedResult();
                continue;
            }
            validIndices.add(i);
            blockPairs.add(new BlacklistRepository.BlockPair(req.getSenderId(), req.getReceiverId()));
        }
        if (validIndices.isEmpty()) {
            return toResultList(results);
        }

        Map<BlacklistRepository.BlockPair, Boolean> blockedMap = checkBlockedBatch(blockPairs);
        List<Integer> allowedIndices = new ArrayList<>(validIndices.size());
        LinkedHashSet<String> receiverIds = new LinkedHashSet<>();
        LinkedHashSet<UserConversationRepository.ConversationKey> conversationKeys = new LinkedHashSet<>();
        for (int index : validIndices) {
            MessageSendPermissionRequest req = requests.get(index);
            BlacklistRepository.BlockPair pair =
                    new BlacklistRepository.BlockPair(req.getSenderId(), req.getReceiverId());
            Boolean blocked = blockedMap == null ? null : blockedMap.get(pair);
            if (blocked == null || Boolean.TRUE.equals(blocked)) {
                results[index] = blockedResult();
            } else {
                allowedIndices.add(index);
                receiverIds.add(req.getReceiverId());
                conversationKeys.add(new UserConversationRepository.ConversationKey(
                        req.getReceiverId(),
                        req.getConversationId()));
            }
        }
        if (allowedIndices.isEmpty()) {
            return toResultList(results);
        }

        Map<String, Integer> globalReceiveOptions = getGlobalReceiveOptionsBatch(receiverIds);
        Map<UserConversationRepository.ConversationKey, Integer> conversationReceiveOptions =
                getConversationReceiveOptionsBatch(conversationKeys);

        for (int index : allowedIndices) {
            MessageSendPermissionRequest req = requests.get(index);
            Integer globalOpt = globalReceiveOptions == null ? null : globalReceiveOptions.get(req.getReceiverId());
            UserConversationRepository.ConversationKey convKey = new UserConversationRepository.ConversationKey(
                    req.getReceiverId(),
                    req.getConversationId());
            Integer convOpt = conversationReceiveOptions == null ? null : conversationReceiveOptions.get(convKey);
            if (globalOpt == null || convOpt == null) {
                results[index] = blockedResult();
            } else {
                results[index] = MessageSendPermissionResult.allow(globalOpt, convOpt);
            }
        }
        return toResultList(results);
    }

    private Map<BlacklistRepository.BlockPair, Boolean> checkBlockedBatch(
            Collection<BlacklistRepository.BlockPair> pairs) {
        if (friendRelationService instanceof BatchBlacklistChecker batchChecker) {
            return batchChecker.isBlockedBatch(pairs);
        }
        Map<BlacklistRepository.BlockPair, Boolean> fallback = new LinkedHashMap<>(pairs.size());
        for (BlacklistRepository.BlockPair pair : pairs) {
            fallback.put(pair, friendRelationService.isBlocked(pair.userId(), pair.targetUserId()));
        }
        return fallback;
    }

    private Map<String, Integer> getGlobalReceiveOptionsBatch(Collection<String> receiverIds) {
        if (userInfoService instanceof BatchUserReceiveOptionReader batchReader) {
            return batchReader.getReceiveOptionsBatch(receiverIds);
        }
        Map<String, Integer> fallback = new LinkedHashMap<>(receiverIds.size());
        for (String receiverId : receiverIds) {
            fallback.put(receiverId, userInfoService.getReceiveOptions(receiverId));
        }
        return fallback;
    }

    private Map<UserConversationRepository.ConversationKey, Integer> getConversationReceiveOptionsBatch(
            Collection<UserConversationRepository.ConversationKey> keys) {
        if (conversationService instanceof BatchConversationReceiveOptionReader batchReader) {
            return batchReader.getReceiveOptionsBatch(keys);
        }
        Map<UserConversationRepository.ConversationKey, Integer> fallback = new LinkedHashMap<>(keys.size());
        for (UserConversationRepository.ConversationKey key : keys) {
            fallback.put(key, conversationService.getReceiveOption(key.ownerUserId(), key.conversationId()));
        }
        return fallback;
    }

    private static boolean isValidRequest(MessageSendPermissionRequest request) {
        return request != null
                && StringUtils.hasText(request.getSenderId())
                && StringUtils.hasText(request.getReceiverId())
                && StringUtils.hasText(request.getConversationId());
    }

    private static MessageSendPermissionResult blockedResult() {
        return MessageSendPermissionResult.blocked(
                ReceiveOption.BLOCK.getCode(),
                ReceiveOption.BLOCK.getCode());
    }

    private static List<MessageSendPermissionResult> toResultList(MessageSendPermissionResult[] results) {
        List<MessageSendPermissionResult> list = new ArrayList<>(results.length);
        for (MessageSendPermissionResult result : results) {
            list.add(result == null ? blockedResult() : result);
        }
        return list;
    }
}
