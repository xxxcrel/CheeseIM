package com.cheeseocean.im.postbook.service.permission;

import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;

/**
 * {@link ConversationPermissionServiceImpl} 测试装配辅助工厂。
 *
 * @author xxxcrel
 */
public final class ConversationPermissionServiceTestFactory {

    private ConversationPermissionServiceTestFactory() {
    }

    public static ConversationPermissionServiceImpl create(GroupMemberRepository groupMemberRepository) {
        return create(groupMemberRepository, null, null);
    }

    public static ConversationPermissionServiceImpl create(
            GroupMemberRepository groupMemberRepository,
            GroupMemberEpochRepository groupMemberEpochRepository,
            UserConversationSyncPointRepository syncPointRepository) {
        return new ConversationPermissionServiceImpl(
                groupMemberRepository,
                groupMemberEpochRepository,
                syncPointRepository);
    }
}
