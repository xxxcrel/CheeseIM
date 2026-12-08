/**
 * CheeseWeb 领域类型与协议枚举。
 * 数值编码与 server/common/common-api/src/main/java/com/cheeseocean/im/common/api/enums/* 严格一致。
 */

export const CommandType = {
  CONNECT: 1,
  AUTH: 10,
  HEARTBEAT: 20,
  CHAT_SEND: 30,
  CHAT_SEND_ACK: 31,
  CHAT_RECV: 32,
  CHAT_READ: 33,
  CHAT_REVOKE: 34,
  FORCE_LOGOUT: 35,
  CHAT_TYPING: 36,
  CHAT_DELIVERY: 37,
  ERROR: 90,
} as const;
export type CommandTypeCode = (typeof CommandType)[keyof typeof CommandType];

export const ChatType = {
  PRIVATE: 1,
  GROUP: 2,
  NOTIFICATION: 3,
} as const;
export type ChatTypeCode = (typeof ChatType)[keyof typeof ChatType];

export const ContentType = {
  TEXT: 101,
  IMAGE: 102,
  VOICE: 103,
  VIDEO: 104,
  FILE: 105,
  LOCATION: 106,
  CUSTOM: 200,
  FRIEND_REQUEST: 201,
  FRIEND_REQUEST_ACCEPTED: 202,
  FRIEND_REQUEST_REJECTED: 203,
  FRIEND_REQUEST_CANCELLED: 204,
  GROUP_DISMISSED: 305,
  GROUP_MEMBER_CHANGED: 308,
  READ_RECEIPT: 2004,
  REVOKE_NOTIFY: 2005,
  TYPING: 4002,
  SYSTEM_NOTIFY: 7001,
  FORCE_LOGOUT: 7002,
} as const;

export const ReceiveOption = {
  RECEIVE: 0,
  BLOCK: 1,
  DO_NOT_DISTURB: 2,
} as const;
export type ReceiveOptionCode = (typeof ReceiveOption)[keyof typeof ReceiveOption];

export const MessageStatus = {
  CREATED: 0,
  ACCEPTED: 1,
  DELIVERED: 2,
  FILTERED: 3,
  FAILED: 4,
  REVOKED: 5,
} as const;

export const TypingAction = {
  START: 1,
  STOP: 2,
} as const;
export type TypingActionCode = (typeof TypingAction)[keyof typeof TypingAction];

export const ControlEventType = {
  READ_ADVANCED: 1,
  MESSAGE_REVOKED: 2,
  TYPING_STARTED: 3,
  TYPING_STOPPED: 4,
  DELIVERY_ADVANCED: 5,
} as const;
export type ControlEventTypeCode = (typeof ControlEventType)[keyof typeof ControlEventType];

export const PlatformType = {
  IOS: 1,
  ANDROID: 2,
  WINDOWS: 3,
  MACOS: 4,
  WEB: 5,
  MINI_WEB: 6,
  LINUX: 7,
  CLI: 8,
} as const;

export const FriendRequestStatus = {
  REJECTED: -1,
  PENDING: 0,
  ACCEPTED: 1,
} as const;

export type ConnectionStatus =
  | "disconnected"
  | "connecting"
  | "authenticating"
  | "connected"
  | "reconnecting";

export type MessageDeliveryState =
  | "sending"
  | "broker_accepted"
  | "delivered"
  | "read"
  | "failed";

export type NavTab = "chats" | "contacts" | "settings";
export type ThemeMode = "light" | "dark" | "system";
export type DensityMode = "comfortable" | "compact";
export type SendKeyMode = "enter" | "mod+enter";
export type WallpaperMode =
  | "mist"
  | "arch"
  | "alpine"
  | "ocean"
  | "solid-obsidian"
  | "solid-slate"
  | "solid-mist"
  | "solid-paper"
  | "solid-sage"
  | "dyn-beam"
  | "dyn-aurora"
  | "dyn-grid";

export interface EndpointConfig {
  /** HTTP API 根地址；留空表示走当前站点相对路径（本地开发由 Vite 代理至 127.0.0.1:18079）。 */
  apiBaseUrl: string;
  /** WebSocket 网关地址；留空表示自动推导 ws(s)://<host>/ws（本地开发由 Vite 代理至 127.0.0.1:5147/ws）。 */
  wsUrl: string;
  /** 开发模式 S2S Secret，仅用于本地快捷登录与建群演练。 */
  serverApiSecret: string;
}

export interface SessionState {
  token: string;
  userId: string;
  deviceId: string;
  platformId: number;
  nickname: string;
  sessionId?: string;
  expireAt?: number;
  loginMode: "phone" | "token";
}

export interface Preferences {
  theme: ThemeMode;
  density: DensityMode;
  sendKey: SendKeyMode;
  soundEnabled: boolean;
  wallpaper: WallpaperMode;
}

export interface ConversationRecord {
  conversationId: string;
  conversationType: number;
  targetId: string;
  kind: "direct" | "group" | "notification";
  title: string;
  subtitle: string;
  lastMessagePreview: string;
  lastMessageTime: number;
  unreadCount: number;
  pinned: boolean;
  receiveOpt: number;
  notification: boolean;
  readSeq: number;
  maxSeq: number;
  peerReadSeq: number;
  peerDeliveredSeq: number;
  updatedAt: number;
}

export interface MessageRecord {
  localId: string;
  conversationId: string;
  seq: number;
  clientMsgId: string;
  serverMsgId: string;
  senderId: string;
  senderName: string;
  receiverId: string;
  groupId: string;
  contentType: number;
  chatType: number;
  text: string;
  sendTime: number;
  createTime: number;
  status: number;
  deliveryState: MessageDeliveryState;
  revoked: boolean;
  revokeOperatorUserId?: string;
  revokeOperatorName?: string;
  revokedAt?: number;
  replyToMsgId?: string;
  replyToPreview?: string;
  attributes?: Record<string, string>;
}

export interface FriendRecord {
  userId: string;
  displayName: string;
  avatarUrl?: string;
  pinned?: boolean;
  createdAt?: number;
}

export interface FriendRequestRecord {
  fromUserId: string;
  toUserId: string;
  requestMessage: string;
  status: number;
  handleMessage: string;
  handlerUserId: string;
  handleTime: number;
  createTime: number;
  updatedAt: number;
}

export interface GroupRecord {
  groupId: string;
  groupName: string;
  avatarUrl?: string;
}

export interface RosterSnapshot {
  friends: FriendRecord[];
  incomingRequests: FriendRequestRecord[];
  outgoingRequests: FriendRequestRecord[];
  groups: GroupRecord[];
}

export interface TypingState {
  senderId: string;
  expiresAt: number;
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

export interface ToastNotice {
  id: number;
  kind: "info" | "warn" | "error";
  text: string;
}
