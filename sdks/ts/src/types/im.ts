/**
 * CheeseIM TypeScript SDK 领域模型、协议枚举与运行时契约。
 * 数值编码与 server/common/common-api/src/main/java/com/cheeseocean/im/common/api/enums/* 保持一致。
 */

export * from "./errorCatalog.generated.js";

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
  SERVER_GOAWAY: 38,
  ERROR: 90,
} as const;
export type CommandTypeCode = (typeof CommandType)[keyof typeof CommandType];

export const GoawayReason = {
  NODE_DRAINING: 1,
  LOAD_REBALANCE: 2,
} as const;
export type GoawayReasonCode = (typeof GoawayReason)[keyof typeof GoawayReason];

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
  REVOKE_NOTIFY: 2005,
  SYSTEM_NOTIFY: 7001,
  FORCE_LOGOUT: 7002,
  SEQ_NUDGE: 7003,
  MESSAGE_SEND_REJECTED: 7004,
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
  // 编码 6（原 HISTORY_GAP_REPAIRED）已退役保留，严禁复用。
  MESSAGE_SEND_REJECTED: 7,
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

export const GroupMemberRole = {
  MEMBER: 1,
  OWNER: 2,
  ADMIN: 3,
} as const;
export type GroupMemberRoleCode = (typeof GroupMemberRole)[keyof typeof GroupMemberRole];

export function groupMemberRoleRank(role?: number): number {
  if (role === GroupMemberRole.OWNER) return 3;
  if (role === GroupMemberRole.ADMIN) return 2;
  return 1;
}

export function isGroupAdminOrOwner(role?: number): boolean {
  return role === GroupMemberRole.OWNER || role === GroupMemberRole.ADMIN;
}

export function canManageGroupMember(operatorRole?: number, targetRole?: number): boolean {
  return isGroupAdminOrOwner(operatorRole) && groupMemberRoleRank(operatorRole) > groupMemberRoleRank(targetRole);
}

export type ConnectionStatus =
  | "disconnected"
  | "connecting"
  | "authenticating"
  | "connected"
  | "reconnecting";

export type MessageDeliveryState =
  | "sending"
  | "sent"
  | "broker_accepted"
  | "committed"
  | "delivered"
  | "read"
  | "failed";

export type MediaTypeName = "IMAGE" | "VOICE" | "VIDEO" | "FILE" | "AVATAR";
export type MediaVariantName = "original" | "thumbnail" | "video_cover";

/** 兼容浏览器 File 与 Node.js Blob 的媒体上传输入类型。 */
export type MediaUploadInput = Blob & { name?: string };

export interface AttachmentPayload {
  attachmentId: string;
  fileName?: string;
  mimeType?: string;
  fileSize?: number;
  width?: number;
  height?: number;
  durationMs?: number;
  sha256?: string;
  thumbAttachmentId?: string;
}

export interface MediaDownloadGrant {
  mediaId: string;
  allowed: boolean;
  errorCode?: number;
  errorMessage?: string;
  downloadUrl?: string;
  headers?: Record<string, string>;
  expiresAtMs?: number;
}

export interface EndpointConfig {
  /** HTTP API 根地址；浏览器环境留空表示走当前站点相对路径。 */
  apiBaseUrl: string;
  /** WebSocket 网关地址；浏览器环境留空表示自动推导 ws(s)://<host>/ws。 */
  wsUrl?: string;
  /** TCP 网关地址（桌面端 Go Core 使用，TS SDK 不直接使用）。 */
  tcpAddr?: string;
  /** 开发模式 S2S Secret，仅用于本地快捷登录与建群演练。 */
  serverApiSecret?: string;
}

export interface SessionState {
  token: string;
  userId: string;
  deviceId: string;
  platformId: number;
  nickname: string;
  avatarUrl?: string;
  sessionId?: string;
  expireAt?: number;
  loginMode: "phone" | "token";
}

export interface ConversationRecord {
  conversationId: string;
  conversationType: number;
  targetId: string;
  kind: "direct" | "group" | "notification";
  title: string;
  subtitle: string;
  avatarUrl?: string;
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
  /** 群聊已解散或当前成员已被移出时的只读归档标记 */
  dismissed?: boolean;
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
  errorCode?: number;
  errorReason?: string;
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

export interface GroupDetailRecord {
  groupId: string;
  groupName: string;
  avatarUrl?: string;
  notification?: string;
  introduction?: string;
  creatorUserId?: string;
  ownerUserId?: string;
  status: number;
  groupType: number;
  memberCount: number;
  myRoleLevel: number;
  myMuteEndTime: number;
  notificationUpdateTime?: number;
  notificationUserId?: string;
  createTime?: number;
}

export interface GroupMemberRecord {
  groupId: string;
  userId: string;
  displayName: string;
  groupNickname?: string;
  userNickname?: string;
  avatarUrl?: string;
  roleLevel: number;
  muteEndTime: number;
  joinTime: number;
}

export interface OnlineDeviceRecord {
  deviceId: string;
  sessionId?: string;
  platformId: number;
  platformName: string;
  gatewayNode?: string;
  connectedAt: number;
  lastActiveTime: number;
  current: boolean;
}

export interface RosterSnapshot {
  friends: FriendRecord[];
  incomingRequests: FriendRequestRecord[];
  outgoingRequests: FriendRequestRecord[];
  groups: GroupRecord[];
}

export interface TypingState {
  senderId: string;
  senderLabel?: string;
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
  peerDeliveredSeq: number;
  peerReadSeq?: number;
}

export interface MessageMutationSyncCursor {
  afterCreatedAt: number;
  afterMutationId: string;
}

export interface MessageMutationRecord {
  mutationId: string;
  conversationId: string;
  serverMsgId: string;
  operatorUserId: string;
  operatorName: string;
  targetSenderId: string;
  targetSenderName: string;
  revokedAt: number;
  mutationVersion: number;
  reason?: string;
}

export interface MessageMutationSyncResult {
  mutations: MessageMutationRecord[];
  nextCreatedAt: number;
  nextMutationId: string;
  hasMore: boolean;
}

export interface RevokeTombstone {
  conversationId: string;
  serverMsgId: string;
  operatorUserId: string;
  operatorName: string;
  targetSenderId: string;
  targetSenderName: string;
  revokedAt: number;
  mutationVersion: number;
}

export type PendingSendStatus = "COMMITTED" | "REJECTED" | "PENDING";

export interface PendingSendStatusItem {
  clientMsgId: string;
  status: PendingSendStatus;
  serverMsgId?: string;
  seq?: number;
  errorCode?: number;
  rejectedAt?: number;
}

export interface PendingSendStatusResult {
  conversationId: string;
  items: PendingSendStatusItem[];
}

export interface ReadSnapshotPageResult {
  items: ReadSnapshot[];
  nextCursor: string;
  hasMore: boolean;
}

export interface MessageSendRejectedPayload {
  conversationId: string;
  serverMsgId: string;
  clientMsgId: string;
  senderId: string;
  code: number;
  permission?: string;
  reason?: string;
  rejectedAt: number;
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
  sendRejected?: MessageSendRejectedPayload;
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

/** 兼容浏览器 WebSocket、Node.js 内置 WebSocket 与 ws 库的最小连接接口。 */
export interface WebSocketLike {
  readonly readyState: number;
  binaryType: string;
  onopen: ((event: unknown) => void) | null;
  onmessage: ((event: { data: unknown }) => void) | null;
  onerror: ((event: unknown) => void) | null;
  onclose: ((event: unknown) => void) | null;
  send(data: ArrayBufferLike | ArrayBufferView): void;
  close(code?: number, reason?: string): void;
}

export interface WebSocketLikeConstructor {
  readonly OPEN?: number;
  new (url: string): WebSocketLike;
}

export type FetchLike = (input: RequestInfo | URL, init?: RequestInit) => Promise<Response>;

export type ImageDimensionsReader = (
  file: MediaUploadInput,
) => Promise<{ width: number; height: number } | null>;
