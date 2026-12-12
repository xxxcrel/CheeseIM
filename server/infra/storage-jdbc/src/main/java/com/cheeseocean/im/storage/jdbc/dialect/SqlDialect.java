package com.cheeseocean.im.storage.jdbc.dialect;

import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcProperties;
import com.zaxxer.hikari.HikariConfig;

/**
 * 关系型存储方言 SPI，收口 PostgreSQL / MySQL 在幂等写入、驱动参数与建表脚本上的差异。
 *
 * <p>公共查询、事务批写与模型映射统一留在 {@code storage-jdbc}，各具体数据库模块只需提供本接口实现与驱动。</p>
 *
 * @author xxxcrel
 */
public interface SqlDialect {

    StorageEngineType engineType();

    String defaultDriverClassName();

    String historySchemaLocation();

    String businessSchemaLocation();

    // ==================== 历史消息平面 ====================

    String insertHistoryIgnoreSql();

    String insertAttachmentIgnoreSql();

    String insertMappingIgnoreSql();

    String insertMutationIgnoreSql();

    // ==================== 业务数据平面（账号、社交、群与序列） ====================

    String insertUserIgnoreSql();

    String insertUserSecurityStateIgnoreSql();

    String insertBlacklistIgnoreSql();

    String insertFriendshipIgnoreSql();

    String insertFriendRequestIgnoreSql();

    String insertGroupIgnoreSql();

    String insertGroupRequestIgnoreSql();

    String insertConversationSequenceIgnoreSql();

    String insertDltAuditIgnoreSql();

    // ==================== 业务数据平面（群成员、会话、热点水位与控制面） ====================

    String insertGroupMemberIgnoreSql();

    String insertGroupMemberEpochIgnoreSql();

    String insertUserConversationIgnoreSql();

    String insertDeliveryPreferenceIgnoreSql();

    String insertSyncPointIgnoreSql();

    String insertDeviceDeliveryIgnoreSql();

    String insertGroupFanoutJobIgnoreSql();

    String insertVersionCursorIgnoreSql();

    String insertVersionLogIgnoreSql();

    String insertControlEventCursorIgnoreSql();

    String insertControlEventIgnoreSql();

    String insertControlEventTargetIgnoreSql();

    /**
     * 向 Hikari 连接池附加方言专属驱动优化参数。
     */
    default void configureDataSource(HikariConfig config, StorageJdbcProperties properties) {
    }
}
