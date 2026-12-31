package com.cheeseocean.im.common.core.business.repository;

import com.cheeseocean.im.common.api.business.domain.Blacklist;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 黑名单仓储抽象接口。
 *
 * <p>负责单向黑名单关系的读写。
 *
 * @author xxxcrel
 */
public interface BlacklistRepository {

    /**
     * 单向黑名单校验对：判断 {@code targetUserId} 是否已把 {@code userId} 拉黑。
     */
    record BlockPair(String userId, String targetUserId) {
    }

    /**
     * 判断 targetUserId 是否已把 userId 拉黑。
     */
    boolean isBlocked(String userId, String targetUserId);

    /**
     * 批量判定黑名单关系，返回入参中 {@code targetUserId} 已将 {@code userId} 拉黑的子集。
     */
    default Set<BlockPair> findBlockedPairs(Collection<BlockPair> pairs) {
        if (pairs == null || pairs.isEmpty()) {
            return Set.of();
        }
        Set<BlockPair> blocked = new LinkedHashSet<>();
        for (BlockPair pair : pairs) {
            if (pair != null
                    && pair.userId() != null && !pair.userId().isBlank()
                    && pair.targetUserId() != null && !pair.targetUserId().isBlank()
                    && isBlocked(pair.userId(), pair.targetUserId())) {
                blocked.add(pair);
            }
        }
        return blocked;
    }

    /**
     * 将目标用户加入黑名单。
     */
    void blockUser(String userId, String targetUserId);

    /**
     * 将目标用户从黑名单移除。
     */
    void unblockUser(String userId, String targetUserId);

    /**
     * 查询某用户拉黑的全部 userId。
     */
    List<String> listBlockedUserIds(String userId);

    /**
     * 查询某用户的完整黑名单记录。
     */
    List<Blacklist> listBlacklist(String userId);
}
