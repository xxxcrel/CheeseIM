import type { ReactNode } from "react";

/**
 * CheeseIM 共享前端领域类型、协议枚举与跨端 UI Store 契约。
 * 数值编码与 server/common/common-api/src/main/java/com/cheeseocean/im/common/api/enums/* 保持一致。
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
  | "broker_accepted"
  | "delivered"
  | "read"
  | "failed";

export type NavTab = "chats" | "contacts" | "settings";
export type MediaTypeName = "IMAGE" | "VOICE" | "VIDEO" | "FILE" | "AVATAR";
export type MediaVariantName = "original" | "thumbnail" | "video_cover";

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
export type ThemeMode = "light" | "dark" | "system";
export type DensityMode = "comfortable" | "compact";
export type SendKeyMode = "enter" | "mod+enter";
export type WallpaperMode =
  | "none"
  | "mist"
  | "dune"
  | "forest"
  | "fjord"
  | "stone"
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
  /** HTTP API 根地址 */
  apiBaseUrl: string;
  /** WebSocket 网关地址（Web 端使用） */
  wsUrl?: string;
  /** TCP 网关地址（桌面端 Go Core 使用） */
  tcpAddr?: string;
  /** 开发模式 S2S Secret（Web 端本地登录与建群使用） */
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

export interface UIPreferences {
  theme: ThemeMode;
  density: DensityMode;
  sendKey: SendKeyMode;
  soundEnabled: boolean;
  /** 舞台或聊天画布背景（Web 端用于舞台，桌面端用于登录页与聊天背景） */
  wallpaper?: WallpaperMode;
  /** 是否开启 WebGL2 液态玻璃（Liquid Glass）交互控件（默认关闭） */
  liquidGlass?: boolean;
  /** 桌面端系统通知开关（可选） */
  desktopNotifications?: boolean;
  /** 桌面端关闭窗口是否释放 WebView 仅保留后台核心（可选） */
  releaseWebViewOnClose?: boolean;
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

export interface SearchMessageHit {
  key: string;
  conversationId: string;
  title: string;
  snippet: string;
  timestamp: number;
  isGroup: boolean;
}

export interface DiagnosticRow {
  label: string;
  value: string;
  fullWidth?: boolean;
}

export interface UIDiagnostics {
  deviceId: string;
  rows: DiagnosticRow[];
}

export interface ToastNotice {
  id: number;
  kind: "info" | "warn" | "error";
  text: string;
}

export interface ReplyTarget {
  serverMsgId: string;
  senderName: string;
  preview: string;
}

/**
 * 共享 UI 组件依赖的统一 Zustand Store 状态与操作契约。
 * CheeseWeb（WS + IndexedDB）与 CheeseDesk（Wails v3 + Go SQLite）各自实现本接口。
 */
export interface IMUIStore {
  session: SessionState | null;
  endpoints: EndpointConfig;
  preferences: UIPreferences;
  connectionState: ConnectionStatus;
  reconnectAttempts: number;
  latencyMs: number | null;
  navTab: NavTab;

  conversations: ConversationRecord[];
  activeConversationId: string;
  activeMessages: MessageRecord[];
  loadingMessages: boolean;
  loadingOlder: boolean;
  hasMoreOlder: boolean;
  typingByConv: Record<string, TypingState>;
  draftsByConv: Record<string, string>;
  replyTarget: ReplyTarget | null;

  roster: RosterSnapshot;
  blacklist: string[];
  userReceiveOpt: number;
  /** 可选：userId -> avatarUrl 缓存，用于消息列表与会话头像实时展示 */
  userAvatars?: Record<string, string>;

  searchOpen: boolean;
  inspectorOpen: boolean;
  createGroupOpen: boolean;
  addFriendOpen: boolean;
  toast: ToastNotice | null;
  forceLogoutNotice: string | null;
  authBusy: boolean;

  updateEndpoints: (patch: Partial<EndpointConfig>) => void;
  updatePreferences: (patch: Partial<UIPreferences>) => void | Promise<void>;

  loginWithPhone: (phone: string, password: string) => Promise<void>;
  loginWithToken: (rawToken: string) => Promise<void>;
  logout: (clearRemote?: boolean) => Promise<void>;
  reconnect: () => void | Promise<void>;

  setNavTab: (tab: NavTab) => void;
  setSearchOpen: (open: boolean) => void;
  setInspectorOpen: (open: boolean) => void;
  setCreateGroupOpen: (open: boolean) => void;
  setAddFriendOpen: (open: boolean) => void;
  setDraft: (conversationId: string, text: string) => void;
  setReplyTarget: (target: ReplyTarget | null) => void;
  showToast: (kind: ToastNotice["kind"], text: string) => void;
  clearToast: () => void;
  clearForceLogoutNotice: () => void;

  selectConversation: (conversationId: string) => Promise<void>;
  syncActiveConversationRead: () => Promise<void>;
  openDirectChat: (targetUserId: string, title?: string) => Promise<void>;
  openGroupChat: (groupId: string, groupName?: string) => Promise<void>;
  loadOlderMessages: () => Promise<void>;
  sendText: (conversationId: string, text: string) => Promise<void>;
  sendMediaFile?: (
    conversationId: string,
    file: File,
    mediaType?: MediaTypeName,
  ) => Promise<void>;
  getMediaDownloadUrl?: (
    mediaId: string,
    variant?: MediaVariantName,
  ) => Promise<string | null>;
  batchResolveMediaUrls?: (
    mediaIds: string[],
    variant?: MediaVariantName,
  ) => Promise<Record<string, string>>;
  revokeMessage: (conversationId: string, serverMsgId: string) => Promise<void>;
  sendTyping: (conversationId: string, starting: boolean) => void | Promise<void>;
  setConversationPinned: (conversationId: string, pinned: boolean) => Promise<void>;
  setConversationReceiveOpt: (conversationId: string, recvMsgOpt: number) => Promise<void>;
  deleteConversation: (conversationId: string) => Promise<void>;

  refreshRoster: () => Promise<void>;
  sendFriendRequest: (friendUserId: string, message: string) => Promise<void>;
  acceptFriendRequest: (friendUserId: string) => Promise<void>;
  rejectFriendRequest: (friendUserId: string) => Promise<void>;
  cancelFriendRequest: (friendUserId: string) => Promise<void>;
  blockUser: (targetUserId: string) => Promise<void>;
  unblockUser: (targetUserId: string) => Promise<void>;

  createGroup: (groupName: string, memberUserIds: string[]) => Promise<void>;
  addGroupMembers: (groupId: string, userIds: string[]) => Promise<void>;
  removeGroupMembers: (groupId: string, userIds: string[]) => Promise<void>;
  dismissGroup: (groupId: string) => Promise<void>;
  getGroupDetail?: (groupId: string) => Promise<GroupDetailRecord>;
  listGroupMembers?: (groupId: string) => Promise<GroupMemberRecord[]>;
  updateGroupInfo?: (
    groupId: string,
    patch: { groupName?: string; notification?: string; introduction?: string; avatarUrl?: string },
  ) => Promise<GroupDetailRecord>;
  leaveGroup?: (groupId: string) => Promise<void>;
  setGroupMemberRole?: (groupId: string, userId: string, roleLevel: number) => Promise<void>;
  muteGroupMember?: (groupId: string, userId: string, muteSeconds: number) => Promise<void>;
  transferGroupOwner?: (groupId: string, newOwnerUserId: string) => Promise<void>;
  updateMyGroupNickname?: (groupId: string, nickname: string) => Promise<void>;

  updateUserReceiveOpt: (receiveOpt: number) => Promise<void>;
  updateNickname: (nickname: string) => Promise<void>;
  updateProfile?: (patch: { nickname?: string; avatarUrl?: string }) => Promise<void>;
  uploadAvatar?: (file: File) => Promise<string>;
  listOnlineDevices?: () => Promise<OnlineDeviceRecord[]>;
  kickoffDevice: (deviceId: string) => Promise<void>;
  kickoffAllDevices: () => Promise<void>;

  searchMessages: (query: string) => Promise<SearchMessageHit[]>;
  getUIDiagnostics: () => UIDiagnostics;
  refreshDiagnostics?: () => Promise<void>;
}

/**
 * 宿主平台能力配置与扩展槽位，将 Web 舞台/壁纸与桌面端窗口/托盘差异隔离在宿主层。
 */
export interface IMPlatformConfig {
  brandName: string;
  variant: "web" | "desktop";
  endpointMode: "web" | "desktop";
  allowTokenLogin: boolean;
  showDesktopNotificationsToggle?: boolean;
  showReleaseWebViewToggle?: boolean;
  allowPopoutWindow?: boolean;
  onOpenPopout?: (conversationId: string, title: string) => void;
  /** macOS 桌面端沉浸式隐藏标题栏（红绿灯嵌入左侧导航轨顶部，顶栏支持原生拖拽） */
  immersiveMacTitlebar?: boolean;
  /** 登录页全屏舞台背景层（Web 端传入 StageBackdrop） */
  renderLoginBackdrop?: () => ReactNode;
  /** 登录卡片右上角附加按钮（如 Web 端背景切换） */
  renderLoginHeaderActions?: () => ReactNode;
  /** 登录页舞台是否为暗底，用于标题字标对比度适配 */
  isDarkLoginBackdrop?: boolean;
  /** 设置「外观」分区的平台扩展内容（如 Web 端舞台壁纸选择器） */
  renderAppearanceExtra?: () => ReactNode;
  /** 可选：解析 IM Token 预览摘要 */
  decodeTokenPreview?: (
    rawToken: string,
  ) => { ok: true; summary: string } | { ok: false; message: string };
  /** 记住账号的 localStorage key */
  rememberPhoneStorageKey?: string;
}
