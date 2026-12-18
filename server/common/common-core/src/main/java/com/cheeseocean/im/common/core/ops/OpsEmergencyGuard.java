package com.cheeseocean.im.common.core.ops;

/**
 * 全站应急止血开关只读端口（纯内存 volatile 读取，零远程 I/O）。
 *
 * @author xxxcrel
 */
public interface OpsEmergencyGuard {

    /** 是否处于全站只读维护模式（拒绝写接口与上行发消息）。 */
    default boolean isMaintenanceReadonly() {
        return false;
    }

    /** 是否允许群聊上行发消息。 */
    default boolean isGroupChatSendEnabled() {
        return true;
    }

    /** 是否允许富媒体创建新上传会话。 */
    default boolean isMediaUploadEnabled() {
        return true;
    }
}
