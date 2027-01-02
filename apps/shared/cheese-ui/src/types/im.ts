import type { ReactNode } from "react";
import type {
  ConnectionStatus,
  ConversationRecord as SdkConversationRecord,
  EndpointConfig,
  GroupDetailRecord,
  GroupMemberRecord,
  MediaTypeName,
  MediaVariantName,
  MessageRecord as SdkMessageRecord,
  OnlineDeviceRecord,
  RosterSnapshot,
  SessionState,
  TypingState,
} from "@cheeseim/sdk/types";
import type { AppLocale, StructuredErrorInfo } from "../../../i18n/errors/index";

export type { AppLocale, StructuredErrorInfo } from "../../../i18n/errors/index";

/**
 * CheeseIM 共享前端领域类型、协议枚举与跨端 UI Store 契约。
 * 协议枚举与核心 IM 领域模型统一复用于 @cheeseim/sdk/types，本文件仅定义 UI 专有类型与 IMUIStore 契约。
 */
export {
  ChatType,
  CommandType,
  ContentType,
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
  type EndpointConfig,
  type FriendRecord,
  type FriendRequestRecord,
  type GroupDetailRecord,
  type GroupMemberRecord,
  type GroupMemberRoleCode,
  type GroupRecord,
  type MediaDownloadGrant,
  type MediaTypeName,
  type MediaVariantName,
  type MessageDeliveryState,
  type OnlineDeviceRecord,
  type ReceiveOptionCode,
  type RosterSnapshot,
  type SessionState,
  type TypingActionCode,
  type TypingState,
} from "@cheeseim/sdk/types";

export interface ConversationRecord extends SdkConversationRecord {
  /** 结构化最后一条消息预览类型（SYSTEM/REVOKE/IMAGE/VOICE/VIDEO/FILE/LOCATION/TEXT 等） */
  lastMessagePreviewType?: string;
  /** 最后一条消息发送者 ID，用于在 REVOKE 预览中区分己方与对方 */
  lastMessageSenderId?: string;
}

export interface MessageRecord extends SdkMessageRecord {
  /** 结构化消息预览类型（来自服务端历史响应或本地按 contentType/revoked 推断） */
  previewType?: string;
}

export type NavTab = "chats" | "agents" | "contacts" | "settings";
export type AgentPermissionMode = "plan" | "ask" | "auto";
export type ThemeMode = "light" | "dark" | "system";

export interface AgentThreadMeta {
  conversationId: string;
  title?: string;
  repoRoot: string;
  worktreePath?: string;
  branchName?: string;
  baseRev?: string;
  activeAgentId: string;
  permissionMode: AgentPermissionMode;
  useWorktree: boolean;
  archived?: boolean;
}

export interface AgentEngineOption {
  id: string;
  displayName: string;
  engineType?: string;
  available?: boolean;
  installHint?: string;
}

export interface AgentPermissionPrompt {
  nonce: string;
  taskId: string;
  title: string;
  detail?: string;
  toolName?: string;
  expiresAt?: number;
}

export interface LiveAgentTurnState {
  taskId: string;
  conversationId: string;
  agentName: string;
  streamingText: string;
  thoughtText?: string;
  steps: Array<{ kind: "think" | "read" | "search" | "exec" | "edit" | "done" | "error"; label: string }>;
  pendingPermission?: AgentPermissionPrompt;
  status: "running" | "waiting_approval" | "succeeded" | "failed" | "cancelled" | "timed_out";
}

export interface AgentDiffSummary {
  baseRev: string;
  files: Array<{ path: string; additions: number; deletions: number }>;
  patch: string;
}

export const AGENT_THREAD_MARKER = "[CheeseIM Agent Thread]";

export function isAgentThreadConversation(
  conv: Pick<ConversationRecord, "conversationId" | "title"> | null | undefined,
  agentThreads?: Readonly<Record<string, AgentThreadMeta>> | null,
): boolean {
  if (!conv) return false;
  if (agentThreads && conv.conversationId in agentThreads) {
    return true;
  }
  if (conv.title && conv.title.includes(AGENT_THREAD_MARKER)) {
    return true;
  }
  return false;
}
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

export interface UIPreferences {
  theme: ThemeMode;
  locale?: AppLocale;
  density: DensityMode;
  sendKey: SendKeyMode;
  soundEnabled: boolean;
  /** 舞台或聊天画布背景（Web 端用于舞台，桌面端用于登录页与聊天背景） */
  wallpaper?: WallpaperMode;
  /** 桌面端应用图标预设标识（可选，默认 obsidian） */
  appIcon?: string;
  /** 是否开启 WebGL2 液态玻璃（Liquid Glass）交互控件（默认关闭） */
  liquidGlass?: boolean;
  /** 桌面端系统通知开关（可选） */
  desktopNotifications?: boolean;
  /** 桌面端关闭窗口是否释放 WebView 仅保留后台核心（可选） */
  releaseWebViewOnClose?: boolean;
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
  error?: StructuredErrorInfo;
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

  /** 可选：个人 Agent Thread 元信息（以 conversationId 为键） */
  agentThreads?: Record<string, AgentThreadMeta>;
  /** 可选：本机 daemon WS 实时推送的逐字流任务状态（以 conversationId 为键） */
  liveAgentTurns?: Record<string, LiveAgentTurnState>;
  /** 可选：已探测的本地 ACP 引擎列表 */
  agentEngines?: AgentEngineOption[];

  searchOpen: boolean;
  inspectorOpen: boolean;
  createGroupOpen: boolean;
  addFriendOpen: boolean;
  toast: ToastNotice | null;
  forceLogoutNotice: string | null;
  authBusy: boolean;
  failedMessageErrors?: Record<string, StructuredErrorInfo>;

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
  showToast: (kind: ToastNotice["kind"], text: string, error?: StructuredErrorInfo) => void;
  showErrorToast?: (err: unknown, fallbackKey?: string) => void;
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
    meta?: { durationMs?: number },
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
  renameGroupBot?: (groupId: string, botUserId: string, displayName: string) => Promise<void>;
  deleteGroupBot?: (groupId: string, botUserId: string) => Promise<void>;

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

  createAgentThread?: (input: {
    title: string;
    repoRoot: string;
    activeAgentId: string;
    permissionMode: AgentPermissionMode;
    useWorktree: boolean;
  }) => Promise<string | void>;
  updateAgentThread?: (
    conversationId: string,
    patch: Partial<Pick<AgentThreadMeta, "activeAgentId" | "permissionMode" | "useWorktree" | "archived">>,
  ) => Promise<void>;
  resetAgentThread?: (conversationId: string) => Promise<void>;
  resolveAgentPermission?: (
    nonce: string,
    decision: "once" | "session" | "deny",
    conversationId?: string,
    taskId?: string,
  ) => Promise<void>;
  reviewThreadDiff?: (conversationId: string) => Promise<AgentDiffSummary | null>;
  commitThreadWorktree?: (conversationId: string, message: string) => Promise<void>;
  mergeThreadWorktree?: (conversationId: string) => Promise<void>;
  cleanupThreadWorktree?: (conversationId: string, force?: boolean) => Promise<void>;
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
