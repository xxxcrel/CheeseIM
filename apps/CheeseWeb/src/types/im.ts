/**
 * CheeseWeb 领域类型与协议枚举入口。
 * 共享视图模型与协议常量统一复用 @cheeseim/ui/types，仅在此扩展 Web 端专有配置与同步游标类型。
 */
export {
  ChatType,
  CommandType,
  ContentType,
  ControlEventType,
  FriendRequestStatus,
  GroupMemberRole,
  MessageStatus,
  PlatformType,
  ReceiveOption,
  TypingAction,
  canManageGroupMember,
  groupMemberRoleRank,
  isGroupAdminOrOwner,
  type AttachmentPayload,
  type ChatTypeCode,
  type CommandTypeCode,
  type ConnectionStatus,
  type ControlEventTypeCode,
  type ConversationRecord,
  type DensityMode,
  type DiagnosticRow,
  type FriendRecord,
  type FriendRequestRecord,
  type GroupDetailRecord,
  type GroupMemberRecord,
  type GroupMemberRoleCode,
  type GroupRecord,
  type IMPlatformConfig,
  type IMUIStore,
  type MediaDownloadGrant,
  type MediaTypeName,
  type MediaVariantName,
  type MessageDeliveryState,
  type MessageRecord,
  type NavTab,
  type OnlineDeviceRecord,
  type ReceiveOptionCode,
  type ReplyTarget,
  type RosterSnapshot,
  type SearchMessageHit,
  type SendKeyMode,
  type SessionState,
  type ThemeMode,
  type ToastNotice,
  type TypingActionCode,
  type TypingState,
  type UIDiagnostics,
  type UIPreferences,
  type WallpaperMode,
} from "@cheeseim/ui/types";
import type {
  EndpointConfig as BaseEndpointConfig,
  UIPreferences,
  WallpaperMode,
} from "@cheeseim/ui/types";

export {
  type ControlEventRecord,
  type ConversationSyncCursor,
  type DiagnosticsSnapshot,
  type ReadSnapshot,
} from "@cheeseim/sdk/types";

export interface EndpointConfig extends BaseEndpointConfig {
  /** HTTP API 根地址；留空表示走当前站点相对路径（本地开发由 Vite 代理至 127.0.0.1:18079）。 */
  apiBaseUrl: string;
  /** WebSocket 网关地址；留空表示自动推导 ws(s)://<host>/ws（本地开发由 Vite 代理至 127.0.0.1:5147/ws）。 */
  wsUrl: string;
  /** 开发模式 S2S Secret，仅用于本地快捷登录与建群演练。 */
  serverApiSecret: string;
}

export interface Preferences extends UIPreferences {
  wallpaper: WallpaperMode;
}
