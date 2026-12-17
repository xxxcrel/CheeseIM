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
  ConnectionStatus,
  EndpointConfig as BaseEndpointConfig,
  UIPreferences,
  WallpaperMode,
} from "@cheeseim/ui/types";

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

export interface ConversationSyncCursor {
  versionId: string;
  version: number;
  idHash: number;
}

export interface ReadSnapshot {
  conversationId: string;
  readSeq: number;
  maxSeq: number;
  unreadCount: number;
}

export interface ControlEventRecord {
  eventId: string;
  cursor: number;
  conversationId: string;
  type: number;
  createdAt: number;
  expiresAt: number;
  read?: {
    conversationId?: string;
    readerId: string;
    readSeq: number;
    updatedAt: number;
  };
  revoke?: {
    conversationId?: string;
    serverMsgId: string;
    operatorUserId: string;
    operatorName: string;
    targetSenderId: string;
    targetSenderName: string;
    revokedAt: number;
    mutationVersion: number;
  };
  delivery?: {
    conversationId?: string;
    recipientId: string;
    deviceId: string;
    deliveredSeq: number;
    updatedAt: number;
  };
}

export interface DiagnosticsSnapshot {
  connectionState: ConnectionStatus;
  wsUrl: string;
  apiBaseUrl: string;
  userId: string;
  deviceId: string;
  platformId: number;
  sessionId: string;
  latencyMs: number | null;
  reconnectAttempts: number;
  controlEventCursor: number;
  conversationCount: number;
  cachedMessageCount: number;
  lastSyncAt: number | null;
}
