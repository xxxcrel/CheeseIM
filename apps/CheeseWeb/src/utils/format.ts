/**
 * CheeseWeb 通用工具入口。
 * 会话 ID、时间格式化与头像辅助函数复用 @cheeseim/ui/utils，协议编解码与 ID 生成复用 @cheeseim/sdk。
 */
export {
  applyVisualPreferences,
  buildDirectConversationId,
  buildGroupConversationId,
  deriveConversationIdFromMessage,
  deriveTargetFromConversationId,
  formatBytes,
  formatDateDivider,
  formatListTimestamp,
  formatMessageTime,
  getAvatarTone,
  getInitials,
  isNotificationConversation,
  isNotificationMessage,
  isRawNotificationJson,
  isSameCalendarDay,
  receiveOptionLabel,
  resolveEffectiveTheme,
  type AvatarTone,
} from "@cheeseim/ui/utils";

export {
  decodeMessageContentPayload,
  decodeUtf8,
  encodeUtf8,
  generateId,
} from "@cheeseim/sdk";
