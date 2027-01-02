import { create } from "zustand";
import {
  AGENT_THREAD_MARKER,
  applyVisualPreferences,
  buildDirectConversationId,
  buildGroupConversationId,
  ChatType,
  deriveTargetFromConversationId,
  extractStructuredError,
  formatBytes,
  formatErrorDisplay,
  inferMediaTypeFromFile,
  inferPreviewTypeFromContentType,
  isNotificationConversation,
  MessageStatus,
  normalizeAppLocale,
  normalizeWallpaperMode,
  PlatformType,
  readImageDimensions,
  ReceiveOption,
  resolveEffectiveTheme,
  resolvePreviewText,
  type AgentDiffSummary,
  type AgentEngineOption,
  type AgentThreadMeta,
  type ConnectionStatus,
  type ConversationRecord,
  type EndpointConfig,
  type IMUIStore,
  type LiveAgentTurnState,
  type MediaTypeName,
  type MediaVariantName,
  type MessageDeliveryState,
  type MessageRecord,
  type NavTab,
  type RosterSnapshot,
  type SearchMessageHit,
  type SessionState,
  type ToastNotice,
  type UIDiagnostics,
  type UIPreferences,
} from "@cheeseim/ui";
import {
  AuthService,
  ChatService,
  RosterService,
  SearchService,
  SettingsService,
  WindowService,
  type ChatBatchEvent,
  type DiagnosticsInfo,
  type ForceLogoutEvent,
  type TypingEvent,
} from "../../bindings/github.com/cheeseim/cheesedesk/internal/service";
import type { Preferences as GoPreferences } from "../../bindings/github.com/cheeseim/cheesedesk/internal/config";
import type {
  ConversationRecord as GoConversationRecord,
  MessageRecord as GoMessageRecord,
  RosterSnapshot as GoRosterSnapshot,
} from "../../bindings/github.com/cheeseim/cheeseim-go-sdk/engine";
import {
  deskBatchGetMediaDownloadUrls,
  deskGetMediaDownloadUrl,
  deskSendMediaBytes,
  fileToBase64,
} from "../services/mediaBridge";
import {
  deskAppIconUrl,
  deskDeleteGroupBot,
  deskGetAgentRuntimeInfo,
  deskGetGroupDetail,
  deskGetMyProfile,
  deskLeaveGroup,
  deskListGroupMembers,
  deskListOnlineDevices,
  deskMuteGroupMember,
  deskRenameGroupBot,
  deskSetGroupMemberRole,
  deskTransferGroupOwner,
  deskUpdateGroupInfo,
  deskUpdateMyGroupNickname,
  deskUpdateProfile,
  deskUploadAvatarBytes,
  type DeskAgentRuntimeInfo,
} from "../services/deskApiBridge";

export { applyVisualPreferences, resolveEffectiveTheme };

const MAX_ACTIVE_WINDOW_MESSAGES = 200;

const emptyRoster: RosterSnapshot = {
  friends: [],
  incomingRequests: [],
  outgoingRequests: [],
  groups: [],
};

const defaultEndpoints: EndpointConfig = {
  apiBaseUrl: "http://127.0.0.1:18079",
  tcpAddr: "127.0.0.1:5148",
};

const defaultPreferences: UIPreferences = {
  theme: "dark",
  locale: "zh-CN",
  appIcon: "obsidian",
  wallpaper: "mist",
  liquidGlass: false,
  density: "comfortable",
  sendKey: "enter",
  soundEnabled: true,
  desktopNotifications: true,
  releaseWebViewOnClose: true,
};

function syncAppIconFavicon(appIcon?: string): void {
  if (typeof document === "undefined") return;
  const iconId = (appIcon || defaultPreferences.appIcon || "obsidian").trim();
  const href = deskAppIconUrl(iconId);
  let link = document.querySelector<HTMLLinkElement>('link[rel="icon"]');
  if (!link) {
    link = document.createElement("link");
    link.rel = "icon";
    link.type = "image/png";
    document.head.appendChild(link);
  }
  if (link.getAttribute("href") !== href) {
    link.setAttribute("href", href);
  }
}

let toastSeq = 1;
let toastTimer: ReturnType<typeof setTimeout> | null = null;
let lastGoPreferences: GoPreferences | null = null;
let cachedPlatformName = "desktop";
let cachedDeviceId = "";
let reconnectInFlight: Promise<void> | null = null;

export interface DeskStoreState extends IMUIStore {
  diagnostics: DiagnosticsInfo | null;
  hydrateFromBackend: () => Promise<void>;
  markConversationRead: (conversationId: string) => Promise<void>;
  applySessionState: (state: string, userId: string) => void;
  applyChatBatch: (batch: ChatBatchEvent) => void;
  applyTyping: (ev: TypingEvent) => void;
  applyRoster: (roster: GoRosterSnapshot) => void;
  applyForceLogout: (ev: ForceLogoutEvent) => void;
}

function mapConnectionState(raw?: string): ConnectionStatus {
  switch (raw) {
    case "connected":
      return "connected";
    case "connecting":
      return "connecting";
    case "syncing":
      return "authenticating";
    case "reconnecting":
      return "reconnecting";
    default:
      return "disconnected";
  }
}

function mapPlatformId(platformName?: string): number {
  const p = (platformName || "").toLowerCase();
  if (p.includes("win")) return PlatformType.WINDOWS;
  if (p.includes("linux")) return PlatformType.LINUX;
  if (p.includes("mac") || p.includes("darwin")) return PlatformType.MACOS;
  return PlatformType.WINDOWS;
}

function normalizeDeliveryState(raw?: string, seq?: number): MessageDeliveryState {
  switch (raw) {
    case "sending":
    case "sent":
    case "broker_accepted":
    case "committed":
    case "delivered":
    case "read":
    case "failed":
      return raw;
    default:
      return (seq ?? 0) > 0 ? "committed" : "sending";
  }
}

function isRawConversationId(value?: string | null): boolean {
  const v = (value || "").trim();
  return (
    !v ||
    v.startsWith("s:") ||
    v.startsWith("g:") ||
    v.startsWith("n:") ||
    v.startsWith("ng:")
  );
}

function resolveConversationDisplayTitle(
  rawTitle: string | undefined,
  conversationId: string,
  targetId: string,
  kind: "direct" | "group" | "notification",
  roster?: RosterSnapshot | null,
): string {
  const cleanRaw =
    rawTitle && rawTitle.trim() !== conversationId && !isRawConversationId(rawTitle)
      ? rawTitle.trim()
      : "";
  if (kind === "group") {
    const group = roster?.groups.find((g) => g.groupId === targetId);
    if (group?.groupName && group.groupName.trim()) {
      return group.groupName.trim();
    }
    return cleanRaw || targetId || conversationId;
  }
  if (kind === "direct") {
    const friend = roster?.friends.find((f) => f.userId === targetId);
    const friendName = friend?.displayName?.trim() || "";
    if (friendName && !isRawConversationId(friendName) && (friendName !== targetId || !cleanRaw)) {
      return friendName;
    }
    return cleanRaw || targetId || conversationId;
  }
  return cleanRaw || targetId || conversationId;
}

function mapConversation(
  raw: GoConversationRecord,
  selfUserId: string,
  roster?: RosterSnapshot | null,
): ConversationRecord {
  const rawWithPreview = raw as GoConversationRecord & {
    lastMessagePreviewType?: string;
    lastMessageSenderId?: string;
  };
  const derived = deriveTargetFromConversationId(raw.conversationId, selfUserId);
  const kind = raw.kind === 1 ? "group" : derived.kind;
  const conversationType =
    kind === "group"
      ? ChatType.GROUP
      : kind === "notification"
        ? ChatType.NOTIFICATION
        : ChatType.PRIVATE;
  const maxSeq = Math.max(raw.serverMaxSeq || 0, raw.syncedMaxSeq || 0);
  const unreadCount = Math.max(0, raw.unreadCount || 0);
  const readSeq = Math.max(0, maxSeq - unreadCount);
  const receiveOpt =
    typeof raw.receiveOpt === "number"
      ? raw.receiveOpt
      : raw.notNotify
        ? ReceiveOption.DO_NOT_DISTURB
        : ReceiveOption.RECEIVE;

  return {
    conversationId: raw.conversationId,
    conversationType,
    targetId: derived.targetId,
    kind,
    title: resolveConversationDisplayTitle(raw.title, raw.conversationId, derived.targetId, kind, roster),
    subtitle: raw.subtitle || "",
    lastMessagePreview: raw.lastMessagePreview || "",
    lastMessagePreviewType: rawWithPreview.lastMessagePreviewType,
    lastMessageSenderId: rawWithPreview.lastMessageSenderId,
    lastMessageTime: raw.lastMessageTime || 0,
    unreadCount,
    pinned: Boolean(raw.pinned),
    receiveOpt,
    notification: kind === "notification",
    readSeq,
    maxSeq,
    peerReadSeq: raw.peerReadSeq || 0,
    peerDeliveredSeq: raw.peerDeliveredSeq || 0,
    updatedAt: raw.lastMessageTime || 0,
  };
}

function mapMessage(raw: GoMessageRecord, selfUserId: string): MessageRecord {
  const rawWithExt = raw as GoMessageRecord & {
    previewType?: string;
    status?: number;
    errorCode?: number;
    errorReason?: string;
  };
  const derived = deriveTargetFromConversationId(raw.conversationId, selfUserId);
  const senderId = raw.senderId || (raw.self ? selfUserId : "");
  const isGroup = derived.kind === "group";
  const localId =
    raw.serverMsgId || raw.clientMsgId || raw.id || `seq-${raw.seq}-${raw.sendTime || 0}`;
  const contentType = raw.contentType || 101;
  const revoked = Boolean(raw.revoked);
  const deliveryState = normalizeDeliveryState(raw.deliveryState, raw.seq);
  const status = revoked
    ? MessageStatus.REVOKED
    : deliveryState === "failed" || rawWithExt.status === MessageStatus.FAILED
      ? MessageStatus.FAILED
      : typeof rawWithExt.status === "number" && rawWithExt.status > 0
        ? rawWithExt.status
        : MessageStatus.DELIVERED;

  return {
    localId,
    conversationId: raw.conversationId,
    seq: raw.seq || 0,
    clientMsgId: raw.clientMsgId || "",
    serverMsgId: raw.serverMsgId || "",
    senderId,
    senderName: raw.senderLabel || senderId,
    receiverId: isGroup ? "" : raw.self ? derived.targetId : selfUserId,
    groupId: isGroup ? derived.targetId : "",
    contentType,
    chatType: isGroup ? ChatType.GROUP : ChatType.PRIVATE,
    text: raw.content || "",
    previewType: rawWithExt.previewType || inferPreviewTypeFromContentType(contentType, revoked),
    sendTime: raw.sendTime || raw.createTime || Date.now(),
    createTime: raw.createTime || raw.sendTime || Date.now(),
    status,
    deliveryState,
    errorCode: rawWithExt.errorCode || undefined,
    errorReason: rawWithExt.errorReason || undefined,
    revoked,
    revokeOperatorUserId: raw.revokedBy || undefined,
    revokeOperatorName: raw.revokedBy || undefined,
    revokedAt: raw.revokedAt || undefined,
  };
}

function mapRoster(raw?: GoRosterSnapshot | null): RosterSnapshot {
  return {
    friends: (raw?.friends ?? []).map((f) => ({
      userId: f.UserID,
      displayName: f.DisplayName || f.UserID,
      avatarUrl: f.AvatarURL || undefined,
    })),
    incomingRequests: (raw?.incomingRequests ?? []).map((r) => ({
      fromUserId: r.FromUserID,
      toUserId: r.ToUserID,
      requestMessage: r.RequestMessage || "",
      status: Number(r.Status ?? 0),
      handleMessage: r.HandleMessage || "",
      handlerUserId: r.HandlerUserID || "",
      handleTime: r.HandleTime || 0,
      createTime: r.CreateTime || 0,
      updatedAt: r.UpdatedAt || 0,
    })),
    outgoingRequests: (raw?.outgoingRequests ?? []).map((r) => ({
      fromUserId: r.FromUserID,
      toUserId: r.ToUserID,
      requestMessage: r.RequestMessage || "",
      status: Number(r.Status ?? 0),
      handleMessage: r.HandleMessage || "",
      handlerUserId: r.HandlerUserID || "",
      handleTime: r.HandleTime || 0,
      createTime: r.CreateTime || 0,
      updatedAt: r.UpdatedAt || 0,
    })),
    groups: (raw?.groups ?? []).map((g) => ({
      groupId: g.GroupID,
      groupName: g.GroupName || g.GroupID,
      avatarUrl: g.AvatarURL || undefined,
    })),
  };
}

function mapGoPreferences(raw?: GoPreferences | null, releaseOverride?: boolean): UIPreferences {
  const theme =
    raw?.theme === "dark" || raw?.theme === "light" || raw?.theme === "system"
      ? raw.theme
      : defaultPreferences.theme;
  const density =
    raw?.density === "compact" || raw?.density === "comfortable"
      ? raw.density
      : defaultPreferences.density;
  const sendKey =
    raw?.sendKey === "mod_enter" || raw?.sendKey === "mod+enter" ? "mod+enter" : "enter";

  return {
    theme,
    locale: normalizeAppLocale(raw?.locale),
    appIcon: raw?.appIcon || defaultPreferences.appIcon,
    wallpaper: normalizeWallpaperMode(raw?.wallpaper, "mist"),
    liquidGlass: Boolean(raw?.liquidGlass ?? defaultPreferences.liquidGlass),
    density,
    sendKey,
    soundEnabled: raw?.soundEnabled ?? defaultPreferences.soundEnabled,
    desktopNotifications: raw?.desktopNotifications ?? defaultPreferences.desktopNotifications,
    releaseWebViewOnClose:
      releaseOverride ?? raw?.releaseWebViewOnClose ?? defaultPreferences.releaseWebViewOnClose,
  };
}

function toGoPreferences(prefs: UIPreferences): GoPreferences {
  return {
    theme: prefs.theme,
    locale: normalizeAppLocale(prefs.locale),
    appIcon: prefs.appIcon || lastGoPreferences?.appIcon || defaultPreferences.appIcon || "obsidian",
    wallpaper: prefs.wallpaper || "mist",
    liquidGlass: Boolean(prefs.liquidGlass),
    density: prefs.density,
    fontSize: lastGoPreferences?.fontSize || "md",
    sendKey: prefs.sendKey === "mod+enter" ? "mod_enter" : "enter",
    soundEnabled: prefs.soundEnabled,
    desktopNotifications: prefs.desktopNotifications ?? true,
    releaseWebViewOnClose: prefs.releaseWebViewOnClose ?? true,
  };
}

function buildSessionState(
  userId: string,
  prev: SessionState | null,
  diag?: DiagnosticsInfo | null,
): SessionState {
  const deviceId = diag?.deviceId || cachedDeviceId || prev?.deviceId || "desk-local";
  const platformId = mapPlatformId(diag?.platform || cachedPlatformName);
  return {
    token: prev?.token || "",
    userId,
    deviceId,
    platformId,
    nickname: prev && prev.userId === userId ? prev.nickname : userId,
    loginMode: prev?.loginMode || "phone",
  };
}

function playSubtleChime(): void {
  try {
    const AudioCtx =
      window.AudioContext ||
      (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
    if (!AudioCtx) return;
    const ctx = new AudioCtx();
    const osc = ctx.createOscillator();
    const gain = ctx.createGain();
    osc.type = "sine";
    osc.frequency.setValueAtTime(740, ctx.currentTime);
    osc.frequency.exponentialRampToValueAtTime(987.77, ctx.currentTime + 0.07);
    gain.gain.setValueAtTime(0.035, ctx.currentTime);
    gain.gain.exponentialRampToValueAtTime(0.0001, ctx.currentTime + 0.16);
    osc.connect(gain);
    gain.connect(ctx.destination);
    osc.start();
    osc.stop(ctx.currentTime + 0.17);
    window.setTimeout(() => void ctx.close().catch(() => {}), 260);
  } catch {
    // 忽略静音或自动播放策略限制
  }
}

function sortConversations(items: ConversationRecord[]): ConversationRecord[] {
  return [...items]
    .filter((c) => !isNotificationConversation(c))
    .sort((a, b) => {
      if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
      if (a.lastMessageTime !== b.lastMessageTime) return b.lastMessageTime - a.lastMessageTime;
      return a.conversationId.localeCompare(b.conversationId);
    });
}

function messageKey(m: MessageRecord): string {
  if (m.serverMsgId) return `s:${m.serverMsgId}`;
  if (m.clientMsgId) return `c:${m.clientMsgId}`;
  if (m.seq > 0) return `q:${m.seq}`;
  return `l:${m.localId}:${m.sendTime}`;
}

function deliveryRank(state?: MessageDeliveryState): number {
  switch (state) {
    case "sending":
      return 1;
    case "broker_accepted":
      return 2;
    case "sent":
    case "committed":
      return 3;
    case "delivered":
      return 4;
    case "read":
      return 5;
    default:
      return 0;
  }
}

function sameMessageSender(a: MessageRecord, b: MessageRecord): boolean {
  if (a.senderId && b.senderId) {
    return a.senderId === b.senderId;
  }
  return true;
}

function mergeSingleMessage(existing: MessageRecord, incoming: MessageRecord): MessageRecord {
  const incomingAuthoritative = incoming.seq > 0;
  const existingAuthoritative = existing.seq > 0;
  const preferExistingPayload = existingAuthoritative && !incomingAuthoritative;
  const revoked = Boolean(existing.revoked || incoming.revoked);

  let deliveryState = existing.deliveryState;
  let status = existing.status;
  let errorCode = existing.errorCode;
  let errorReason = existing.errorReason;

  if (incoming.deliveryState === "failed") {
    if (existing.seq <= 0 && deliveryRank(existing.deliveryState) < deliveryRank("committed")) {
      deliveryState = "failed";
      status = MessageStatus.FAILED;
      errorCode = incoming.errorCode ?? existing.errorCode;
      errorReason = incoming.errorReason ?? existing.errorReason;
    }
  } else {
    if (deliveryRank(incoming.deliveryState) >= deliveryRank(existing.deliveryState)) {
      deliveryState = incoming.deliveryState;
      if (deliveryRank(deliveryState) >= deliveryRank("committed")) {
        errorCode = undefined;
        errorReason = undefined;
      }
    }
    if (!preferExistingPayload) {
      status = revoked ? MessageStatus.REVOKED : incoming.status;
    }
  }

  return {
    ...existing,
    ...incoming,
    localId: existing.localId,
    seq: incomingAuthoritative ? incoming.seq : existing.seq,
    serverMsgId: incomingAuthoritative
      ? incoming.serverMsgId || existing.serverMsgId
      : existingAuthoritative
        ? existing.serverMsgId || incoming.serverMsgId
        : incoming.serverMsgId || existing.serverMsgId,
    clientMsgId: incoming.clientMsgId || existing.clientMsgId,
    contentType: preferExistingPayload
      ? existing.contentType || incoming.contentType
      : incoming.contentType || existing.contentType,
    text: revoked
      ? ""
      : incomingAuthoritative
        ? incoming.text
        : existingAuthoritative
          ? existing.text
          : incoming.text || existing.text,
    previewType: preferExistingPayload
      ? existing.previewType || incoming.previewType
      : incoming.previewType || existing.previewType,
    sendTime: preferExistingPayload
      ? existing.sendTime || incoming.sendTime
      : incoming.sendTime || existing.sendTime,
    createTime: preferExistingPayload
      ? existing.createTime || incoming.createTime
      : incoming.createTime || existing.createTime,
    status: revoked ? MessageStatus.REVOKED : status,
    deliveryState,
    errorCode,
    errorReason,
    revoked,
    revokeOperatorUserId: incoming.revokeOperatorUserId || existing.revokeOperatorUserId,
    revokeOperatorName: incoming.revokeOperatorName || existing.revokeOperatorName,
    revokedAt: incoming.revokedAt || existing.revokedAt,
  };
}

function mergeMessages(
  existing: MessageRecord[],
  incoming: MessageRecord[],
  selfUserId = "",
  peerDeliveredSeq = 0,
  peerReadSeq = 0,
): MessageRecord[] {
  const result = [...existing];
  for (const msg of incoming) {
    const idx = result.findIndex(
      (item) =>
        (msg.serverMsgId && item.serverMsgId === msg.serverMsgId) ||
        (msg.clientMsgId &&
          item.clientMsgId === msg.clientMsgId &&
          sameMessageSender(item, msg) &&
          (!msg.serverMsgId || !item.serverMsgId || msg.serverMsgId === item.serverMsgId)) ||
        (msg.seq > 0 &&
          item.seq === msg.seq &&
          (!msg.serverMsgId || !item.serverMsgId || msg.serverMsgId === item.serverMsgId)) ||
        messageKey(item) === messageKey(msg),
    );
    if (idx >= 0) {
      result[idx] = mergeSingleMessage(result[idx], msg);
    } else {
      result.push(msg);
    }
  }
  const decorated =
    selfUserId && (peerDeliveredSeq > 0 || peerReadSeq > 0)
      ? applyWatermarksToMessages(result, selfUserId, peerDeliveredSeq, peerReadSeq)
      : result;
  decorated.sort((a, b) => {
    if (a.seq > 0 && b.seq > 0 && a.seq !== b.seq) return a.seq - b.seq;
    if (a.sendTime !== b.sendTime) return a.sendTime - b.sendTime;
    return a.localId.localeCompare(b.localId);
  });
  return decorated;
}

function applyWatermarksToMessages(
  items: MessageRecord[],
  selfUserId: string,
  peerDeliveredSeq: number,
  peerReadSeq: number,
): MessageRecord[] {
  if (!selfUserId) return items;
  let changed = false;
  const next = items.map((m) => {
    if (m.senderId !== selfUserId || m.seq <= 0 || m.deliveryState === "failed") {
      return m;
    }
    if (peerReadSeq > 0 && m.seq <= peerReadSeq && m.deliveryState !== "read") {
      changed = true;
      return { ...m, deliveryState: "read" as const };
    }
    if (
      peerDeliveredSeq > 0 &&
      m.seq <= peerDeliveredSeq &&
      m.deliveryState !== "read" &&
      m.deliveryState !== "delivered"
    ) {
      changed = true;
      return { ...m, deliveryState: "delivered" as const };
    }
    if (m.deliveryState === "sent" || deliveryRank(m.deliveryState) < deliveryRank("committed")) {
      changed = true;
      return { ...m, deliveryState: "committed" as const };
    }
    return m;
  });
  return changed ? next : items;
}

function trimMessageWindow(items: MessageRecord[]): MessageRecord[] {
  if (items.length <= MAX_ACTIVE_WINDOW_MESSAGES) return items;
  return items.slice(items.length - MAX_ACTIVE_WINDOW_MESSAGES);
}

let agentDaemonInfo: DeskAgentRuntimeInfo | null = null;
let agentWs: WebSocket | null = null;
let agentWsReconnectTimer: ReturnType<typeof setTimeout> | null = null;
let agentWsDisposed = false;

async function agentDaemonFetch<T>(
  path: string,
  init: RequestInit = {},
): Promise<T> {
  if (!agentDaemonInfo || !agentDaemonInfo.running) {
    agentDaemonInfo = await deskGetAgentRuntimeInfo();
  }
  if (!agentDaemonInfo || !agentDaemonInfo.running || !agentDaemonInfo.addr) {
    throw new Error("本机 Agent Core 未运行");
  }
  const res = await fetch(`http://${agentDaemonInfo.addr}${path}`, {
    ...init,
    headers: {
      Authorization: `Bearer ${agentDaemonInfo.authToken}`,
      "Content-Type": "application/json",
      ...(init.headers || {}),
    },
  });
  if (!res.ok) {
    const body = await res.text().catch(() => "");
    throw new Error(body || `Agent daemon HTTP ${res.status}`);
  }
  return (await res.json()) as T;
}

function stopAgentWs(): void {
  agentWsDisposed = true;
  if (agentWsReconnectTimer) {
    clearTimeout(agentWsReconnectTimer);
    agentWsReconnectTimer = null;
  }
  if (agentWs) {
    try {
      agentWs.close();
    } catch {
      // ignore
    }
    agentWs = null;
  }
}

function mapDaemonStepKind(
  rawKind: string | undefined,
): LiveAgentTurnState["steps"][number]["kind"] {
  switch (rawKind) {
    case "read":
      return "read";
    case "search":
      return "search";
    case "exec":
    case "execute":
      return "exec";
    case "edit":
      return "edit";
    case "error":
      return "error";
    case "done":
      return "done";
    default:
      return "think";
  }
}

function normalizeDaemonThreads(raw: unknown): Record<string, AgentThreadMeta> {
  const out: Record<string, AgentThreadMeta> = {};
  if (!Array.isArray(raw)) return out;
  for (const item of raw) {
    if (!item || typeof item !== "object") continue;
    const t = item as Record<string, unknown>;
    const conversationId = String(t.conversationId ?? "");
    if (!conversationId) continue;
    out[conversationId] = {
      conversationId,
      title: typeof t.title === "string" ? t.title : undefined,
      repoRoot: String(t.repoRoot ?? ""),
      worktreePath: typeof t.worktreePath === "string" ? t.worktreePath : undefined,
      branchName: typeof t.branchName === "string" ? t.branchName : undefined,
      baseRev: typeof t.baseRev === "string" ? t.baseRev : undefined,
      activeAgentId: String(t.activeAgentId ?? "agy"),
      permissionMode:
        t.permissionMode === "plan" || t.permissionMode === "auto" ? t.permissionMode : "ask",
      useWorktree: Boolean(t.useWorktree),
      archived: Boolean(t.archived),
    };
  }
  return out;
}

function normalizeDaemonEngines(raw: unknown): AgentEngineOption[] {
  if (!Array.isArray(raw)) return [];
  return raw
    .filter((item): item is Record<string, unknown> => Boolean(item && typeof item === "object"))
    .map((e) => ({
      id: String(e.id ?? e.engineType ?? ""),
      displayName: String(e.displayName ?? e.name ?? e.id ?? ""),
      engineType: typeof e.engineType === "string" ? e.engineType : undefined,
      available: typeof e.available === "boolean" ? e.available : undefined,
      installHint: typeof e.installHint === "string" ? e.installHint : undefined,
    }))
    .filter((e) => Boolean(e.id));
}

/**
 * CheeseDesk 跨平台桌面端（Wails v3）统一前端 Store：
 * 实现共享 IMUIStore 契约，将 Go Core 服务与 Wails 事件桥接至 @cheeseim/ui 视图树。
 */
export const useDeskStore = create<DeskStoreState>((set, get) => ({
  session: null,
  endpoints: defaultEndpoints,
  preferences: defaultPreferences,
  connectionState: "disconnected",
  reconnectAttempts: 0,
  latencyMs: null,
  navTab: "chats",

  conversations: [],
  activeConversationId: "",
  activeMessages: [],
  loadingMessages: false,
  loadingOlder: false,
  hasMoreOlder: true,
  typingByConv: {},
  draftsByConv: {},
  replyTarget: null,

  roster: emptyRoster,
  blacklist: [],
  userReceiveOpt: ReceiveOption.RECEIVE,

  searchOpen: false,
  inspectorOpen: false,
  createGroupOpen: false,
  addFriendOpen: false,
  toast: null,
  forceLogoutNotice: null,
  authBusy: false,
  diagnostics: null,
  failedMessageErrors: {},

  hydrateFromBackend: async () => {
    try {
      const [defaults, goSession, releaseMode, rawPrefs] = await Promise.all([
        AuthService.GetDefaults().catch(() => null),
        AuthService.GetSession(),
        WindowService.GetReleaseWebViewOnClose().catch(() => true),
        SettingsService.GetPreferences().catch(() => null),
      ]);

      if (defaults) {
        cachedPlatformName = defaults.platform || cachedPlatformName;
        cachedDeviceId = defaults.deviceId || cachedDeviceId;
      }
      if (rawPrefs) {
        lastGoPreferences = rawPrefs;
      }

      const mergedPrefs = mapGoPreferences(rawPrefs, releaseMode);
      applyVisualPreferences(mergedPrefs);
      syncAppIconFavicon(mergedPrefs.appIcon);

      const endpoints: EndpointConfig = {
        apiBaseUrl: defaults?.apiBaseUrl || get().endpoints.apiBaseUrl,
        tcpAddr: defaults?.tcpAddr || get().endpoints.tcpAddr,
      };

      const isLoggedIn = Boolean(goSession.userId && goSession.state !== "logged_out");
      const nextSession = isLoggedIn
        ? buildSessionState(goSession.userId, get().session, get().diagnostics)
        : null;

      set({
        endpoints,
        preferences: mergedPrefs,
        connectionState: mapConnectionState(goSession.state),
        session: nextSession,
      });

      if (isLoggedIn) {
        const [rawConvs, rawRoster, blacklist, receiveOpt, diagnostics, myProfile] = await Promise.all([
          ChatService.ListConversations().catch(() => []),
          RosterService.GetRoster().catch(() => null),
          RosterService.ListBlacklist().catch(() => []),
          SettingsService.GetUserReceiveOption().catch(() => ReceiveOption.RECEIVE),
          SettingsService.GetDiagnostics().catch(() => null),
          deskGetMyProfile().catch(() => null),
        ]);
        const selfId = goSession.userId;
        const mappedRoster = mapRoster(rawRoster);
        set((prev) => {
          const baseSession = buildSessionState(selfId, prev.session, diagnostics);
          const nextConversations = sortConversations(
            (rawConvs ?? []).map((c) => mapConversation(c, selfId, mappedRoster)),
          );
          const activeConv = prev.activeConversationId
            ? nextConversations.find((c) => c.conversationId === prev.activeConversationId)
            : undefined;
          const nextActiveMessages = activeConv
            ? applyWatermarksToMessages(
                prev.activeMessages,
                selfId,
                activeConv.peerDeliveredSeq,
                activeConv.peerReadSeq,
              )
            : prev.activeMessages;
          return {
            session: myProfile
              ? {
                  ...baseSession,
                  nickname: myProfile.nickname || baseSession.nickname,
                  avatarUrl: myProfile.avatarUrl || baseSession.avatarUrl,
                }
              : baseSession,
            conversations: nextConversations,
            activeMessages: nextActiveMessages,
            roster: mappedRoster,
            blacklist: blacklist ?? [],
            userReceiveOpt: receiveOpt ?? ReceiveOption.RECEIVE,
            diagnostics,
          };
        });
        const currentActiveId = get().activeConversationId;
        if (currentActiveId) {
          void ChatService.OpenConversation(currentActiveId, 60)
            .then((rawMsgs) => {
              if (get().activeConversationId !== currentActiveId) return;
              const conv = get().conversations.find((c) => c.conversationId === currentActiveId);
              const mapped = (rawMsgs ?? []).map((m) => mapMessage(m, selfId));
              set((prev) => ({
                activeMessages: trimMessageWindow(
                  mergeMessages(
                    prev.activeMessages,
                    mapped,
                    selfId,
                    conv?.peerDeliveredSeq ?? 0,
                    conv?.peerReadSeq ?? 0,
                  ),
                ),
              }));
            })
            .catch(() => {});
        }
        // 初始化连接内嵌 agent-core daemon 并订阅本机 WS 逐字流
        void (async () => {
          try {
            const info = await deskGetAgentRuntimeInfo();
            agentDaemonInfo = info;
            if (!info.running || !info.addr) return;
            const [enginesRaw, threadsRaw] = await Promise.all([
              agentDaemonFetch<unknown>("/v1/agents/detect").catch(() => []),
              agentDaemonFetch<unknown>("/v1/threads").catch(() => []),
            ]);
            set({
              agentEngines: normalizeDaemonEngines(enginesRaw),
              agentThreads: normalizeDaemonThreads(threadsRaw),
            });
            agentWsDisposed = false;
            const connectWs = () => {
              if (agentWsDisposed || !agentDaemonInfo?.wsUrl) return;
              if (agentWs) {
                try {
                  agentWs.close();
                } catch {
                  // ignore
                }
              }
              const ws = new WebSocket(agentDaemonInfo.wsUrl);
              agentWs = ws;
              ws.onmessage = (evt) => {
                let msg: {
                  type?: string;
                  conversationId?: string;
                  taskId?: string;
                  payload?: Record<string, unknown>;
                };
                try {
                  msg = JSON.parse(String(evt.data ?? ""));
                } catch {
                  return;
                }
                const convId = msg.conversationId || "";
                const taskId = msg.taskId || "";
                const payload = msg.payload || {};
                if (!convId && msg.type !== "runtime_yielding") return;
                if (msg.type === "runtime_yielding") {
                  if (agentWsReconnectTimer) clearTimeout(agentWsReconnectTimer);
                  agentWsReconnectTimer = setTimeout(() => {
                    void deskGetAgentRuntimeInfo()
                      .then((nextInfo) => {
                        agentDaemonInfo = nextInfo;
                        if (nextInfo.running) connectWs();
                      })
                      .catch(() => {});
                  }, 1500);
                  return;
                }
                set((prev) => {
                  const current = { ...(prev.liveAgentTurns || {}) };
                  const existing = current[convId];
                  switch (msg.type) {
                    case "turn_started":
                      current[convId] = {
                        taskId,
                        conversationId: convId,
                        agentName: String(payload.agentName ?? "Agent"),
                        streamingText: "",
                        steps: [],
                        status: "running",
                      };
                      break;
                    case "text_delta":
                      if (existing && existing.taskId === taskId) {
                        current[convId] = {
                          ...existing,
                          streamingText: existing.streamingText + String(payload.text ?? ""),
                        };
                      }
                      break;
                    case "tool_step":
                      if (existing && existing.taskId === taskId) {
                        const label = String(payload.title ?? payload.kind ?? "step").slice(0, 80);
                        const nextSteps = [
                          ...existing.steps,
                          { kind: mapDaemonStepKind(String(payload.kind ?? "")), label },
                        ].slice(-16);
                        current[convId] = { ...existing, steps: nextSteps };
                      }
                      break;
                    case "permission_requested":
                      if (existing && existing.taskId === taskId) {
                        current[convId] = {
                          ...existing,
                          status: "waiting_approval",
                          pendingPermission: {
                            nonce: String(payload.nonce ?? ""),
                            taskId,
                            title: String(payload.toolTitle ?? "需要审批"),
                            detail: typeof payload.toolKind === "string" ? payload.toolKind : undefined,
                            expiresAt: typeof payload.expiresAt === "number" ? payload.expiresAt : undefined,
                          },
                        };
                      }
                      break;
                    case "permission_resolved":
                      if (existing && existing.taskId === taskId) {
                        current[convId] = {
                          ...existing,
                          status: "running",
                          pendingPermission: undefined,
                        };
                      }
                      break;
                    case "turn_completed":
                      if (existing && existing.taskId === taskId) {
                        delete current[convId];
                      }
                      break;
                    default:
                      return prev;
                  }
                  return { liveAgentTurns: current };
                });
              };
              ws.onclose = () => {
                if (agentWs === ws) agentWs = null;
                if (!agentWsDisposed) {
                  if (agentWsReconnectTimer) clearTimeout(agentWsReconnectTimer);
                  agentWsReconnectTimer = setTimeout(connectWs, 3000);
                }
              };
            };
            connectWs();
          } catch {
            // 未运行 agent-core 时静默跳过，保持普通 IM 功能可用
          }
        })();
      }
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  updateEndpoints: (patch) => {
    set((prev) => ({
      endpoints: { ...prev.endpoints, ...patch },
    }));
  },

  updatePreferences: async (patch) => {
    const next: UIPreferences = { ...get().preferences, ...patch };
    applyVisualPreferences(next);
    syncAppIconFavicon(next.appIcon);
    set({ preferences: next });
    try {
      const saved = await SettingsService.SavePreferences(toGoPreferences(next));
      lastGoPreferences = saved;
      const mapped = mapGoPreferences(saved);
      syncAppIconFavicon(mapped.appIcon);
      set({ preferences: mapped });
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  loginWithPhone: async (phone, password) => {
    const { endpoints } = get();
    set({ authBusy: true, forceLogoutNotice: null });
    try {
      await AuthService.LoginWithPhone({
        phone: phone.trim(),
        password,
        apiBaseUrl: endpoints.apiBaseUrl,
        tcpAddr: endpoints.tcpAddr || defaultEndpoints.tcpAddr!,
      });
      await get().hydrateFromBackend();
    } finally {
      set({ authBusy: false });
    }
  },

  loginWithToken: async (rawToken) => {
    const { endpoints } = get();
    const clean = rawToken.trim().replace(/^Bearer\s+/i, "");
    set({ authBusy: true, forceLogoutNotice: null });
    try {
      await AuthService.LoginWithToken({
        imToken: clean,
        apiBaseUrl: endpoints.apiBaseUrl,
        tcpAddr: endpoints.tcpAddr || defaultEndpoints.tcpAddr!,
      });
      await get().hydrateFromBackend();
    } finally {
      set({ authBusy: false });
    }
  },

  logout: async () => {
    stopAgentWs();
    try {
      await AuthService.Logout();
    } finally {
      set({
        session: null,
        connectionState: "disconnected",
        conversations: [],
        activeConversationId: "",
        activeMessages: [],
        typingByConv: {},
        draftsByConv: {},
        replyTarget: null,
        roster: emptyRoster,
        blacklist: [],
        agentThreads: {},
        liveAgentTurns: {},
        searchOpen: false,
        inspectorOpen: false,
        createGroupOpen: false,
        addFriendOpen: false,
        forceLogoutNotice: null,
      });
    }
  },

  reconnect: async () => {
    if (reconnectInFlight) {
      return reconnectInFlight;
    }
    reconnectInFlight = (async () => {
      try {
        set({ connectionState: "reconnecting" });
        await AuthService.Reconnect();
        await get().hydrateFromBackend();
        get().showToast("info", "已重新连接并完成增量同步");
      } catch (err) {
        set({ connectionState: "disconnected" });
        get().showErrorToast?.(err);
      } finally {
        reconnectInFlight = null;
      }
    })();
    return reconnectInFlight;
  },

  setNavTab: (tab: NavTab) => set({ navTab: tab }),
  setSearchOpen: (open) => set({ searchOpen: open }),
  setInspectorOpen: (open) => set({ inspectorOpen: open }),
  setCreateGroupOpen: (open) => set({ createGroupOpen: open }),
  setAddFriendOpen: (open) => set({ addFriendOpen: open }),
  setDraft: (conversationId, text) =>
    set((prev) => ({
      draftsByConv: { ...prev.draftsByConv, [conversationId]: text },
    })),
  setReplyTarget: (target) => set({ replyTarget: target }),

  showToast: (kind: ToastNotice["kind"], text: string, error) => {
    if (toastTimer) clearTimeout(toastTimer);
    const id = ++toastSeq;
    set({ toast: { id, kind, text, error } });
    toastTimer = setTimeout(() => {
      if (get().toast?.id === id) {
        set({ toast: null });
      }
    }, 3200);
  },

  showErrorToast: (err, fallbackKey = "GENERIC_ERROR") => {
    const locale = normalizeAppLocale(get().preferences.locale);
    const info = extractStructuredError(err, fallbackKey);
    get().showToast("error", formatErrorDisplay(locale, info), info);
  },

  clearToast: () => {
    if (toastTimer) clearTimeout(toastTimer);
    set({ toast: null });
  },

  clearForceLogoutNotice: () => set({ forceLogoutNotice: null }),

  selectConversation: async (conversationId) => {
    const prev = get().activeConversationId;
    if (prev && prev !== conversationId) {
      void ChatService.SendTyping(prev, false).catch(() => {});
    }
    set({
      activeConversationId: conversationId,
      activeMessages: [],
      replyTarget: null,
      loadingMessages: true,
      hasMoreOlder: true,
      navTab: "chats",
    });
    if (!conversationId) {
      set({ loadingMessages: false });
      return;
    }
    try {
      const selfId = get().session?.userId || "";
      const rawMsgs = (await ChatService.OpenConversation(conversationId, 60)) ?? [];
      const mapped = trimMessageWindow(rawMsgs.map((m) => mapMessage(m, selfId)));
      if (get().activeConversationId !== conversationId) {
        return;
      }
      set({
        activeMessages: mapped,
        loadingMessages: false,
        hasMoreOlder: mapped.length >= 40 || (mapped[0]?.seq ?? 0) > 1,
      });
      const lastSeq = mapped.reduce((max, item) => (item.seq > max ? item.seq : max), 0);
      if (lastSeq > 0) {
        void ChatService.MarkRead(conversationId, lastSeq).catch(() => {});
      }
    } catch (err) {
      set({ loadingMessages: false });
      get().showErrorToast?.(err);
    }
  },

  syncActiveConversationRead: async () => {
    const { activeConversationId, activeMessages, conversations } = get();
    if (!activeConversationId) return;
    const conv = conversations.find((c) => c.conversationId === activeConversationId);
    const msgMax = activeMessages.reduce((max, m) => (m.seq > max ? m.seq : max), 0);
    const maxSeq = Math.max(msgMax, conv?.maxSeq || 0);
    if (maxSeq > 0) {
      await ChatService.MarkRead(activeConversationId, maxSeq).catch(() => {});
    }
  },

  openDirectChat: async (targetUserId, title) => {
    const selfId = get().session?.userId;
    if (!selfId || !targetUserId.trim()) return;
    const cleanTarget = targetUserId.trim();
    const convId = buildDirectConversationId(selfId, cleanTarget);
    const existing = get().conversations.find((c) => c.conversationId === convId);
    if (!existing) {
      const stub: ConversationRecord = {
        conversationId: convId,
        conversationType: ChatType.PRIVATE,
        targetId: cleanTarget,
        kind: "direct",
        title: title || cleanTarget,
        subtitle: "",
        lastMessagePreview: "",
        lastMessageTime: Date.now(),
        unreadCount: 0,
        pinned: false,
        receiveOpt: ReceiveOption.RECEIVE,
        notification: false,
        readSeq: 0,
        maxSeq: 0,
        peerReadSeq: 0,
        peerDeliveredSeq: 0,
        updatedAt: Date.now(),
      };
      set((prev) => ({
        conversations: sortConversations([stub, ...prev.conversations]),
      }));
    }
    await get().selectConversation(convId);
  },

  openGroupChat: async (groupId, groupName) => {
    if (!groupId.trim()) return;
    const cleanGroupId = groupId.trim();
    const convId = buildGroupConversationId(cleanGroupId);
    const existing = get().conversations.find((c) => c.conversationId === convId);
    if (!existing) {
      const stub: ConversationRecord = {
        conversationId: convId,
        conversationType: ChatType.GROUP,
        targetId: cleanGroupId,
        kind: "group",
        title: groupName || cleanGroupId,
        subtitle: "",
        lastMessagePreview: "",
        lastMessageTime: Date.now(),
        unreadCount: 0,
        pinned: false,
        receiveOpt: ReceiveOption.RECEIVE,
        notification: false,
        readSeq: 0,
        maxSeq: 0,
        peerReadSeq: 0,
        peerDeliveredSeq: 0,
        updatedAt: Date.now(),
      };
      set((prev) => ({
        conversations: sortConversations([stub, ...prev.conversations]),
      }));
    }
    await get().selectConversation(convId);
  },

  loadOlderMessages: async () => {
    const { activeConversationId, activeMessages, loadingOlder, hasMoreOlder } = get();
    if (!activeConversationId || loadingOlder || !hasMoreOlder) return;
    const oldestSeq = activeMessages.find((m) => m.seq > 0)?.seq ?? 0;
    if (oldestSeq <= 1) {
      set({ hasMoreOlder: false });
      return;
    }
    set({ loadingOlder: true });
    try {
      const selfId = get().session?.userId || "";
      const olderRaw = (await ChatService.LoadOlderMessages(activeConversationId, oldestSeq, 50)) ?? [];
      if (get().activeConversationId !== activeConversationId) return;
      if (olderRaw.length === 0) {
        set({ loadingOlder: false, hasMoreOlder: false });
        return;
      }
      const older = olderRaw.map((m) => mapMessage(m, selfId));
      const activeConv = get().conversations.find(
        (c) => c.conversationId === activeConversationId,
      );
      const merged = mergeMessages(
        older,
        get().activeMessages,
        selfId,
        activeConv?.peerDeliveredSeq ?? 0,
        activeConv?.peerReadSeq ?? 0,
      );
      set({
        activeMessages: merged.slice(0, MAX_ACTIVE_WINDOW_MESSAGES),
        loadingOlder: false,
        hasMoreOlder: older.length >= 50 && (older[0]?.seq ?? 0) > 1,
      });
    } catch (err) {
      set({ loadingOlder: false });
      get().showErrorToast?.(err);
    }
  },

  sendText: async (conversationId, text) => {
    const clean = text.trim();
    if (!conversationId || !clean) return;
    const thread = get().agentThreads?.[conversationId];
    if (thread) {
      const reply = get().replyTarget;
      const selfId = get().session?.userId || "";
      try {
        await agentDaemonFetch<{ taskId: string }>(
          `/v1/threads/${encodeURIComponent(conversationId)}/turns`,
          {
            method: "POST",
            body: JSON.stringify({
              prompt: clean,
              quotedText: reply ? `${reply.senderName}: ${reply.preview}` : "",
              senderId: selfId,
              isOwner: true,
            }),
          },
        );
        set((prev) => ({
          draftsByConv: { ...prev.draftsByConv, [conversationId]: "" },
          replyTarget: null,
        }));
      } catch (err) {
        get().showErrorToast?.(err);
      }
      return;
    }
    const reply = get().replyTarget;
    const payload = reply ? `> ${reply.senderName}: ${reply.preview}\n${clean}` : clean;
    try {
      await ChatService.SendText(conversationId, payload);
      set((prev) => ({
        draftsByConv: { ...prev.draftsByConv, [conversationId]: "" },
        replyTarget: null,
      }));
    } catch (err) {
      const info = extractStructuredError(err);
      const latestFailed = [...get().activeMessages]
        .reverse()
        .find((m) => m.conversationId === conversationId && m.deliveryState === "failed");
      if (latestFailed) {
        const key = latestFailed.clientMsgId || latestFailed.localId;
        set((prev) => ({
          failedMessageErrors: { ...prev.failedMessageErrors, [key]: info },
        }));
      }
      get().showErrorToast?.(err);
    }
  },

  sendMediaFile: async (conversationId, file, mediaType) => {
    if (!conversationId || !file) return;
    const resolvedType: MediaTypeName = mediaType ?? inferMediaTypeFromFile(file);
    try {
      const [base64, dims] = await Promise.all([
        fileToBase64(file),
        resolvedType === "IMAGE" ? readImageDimensions(file) : Promise.resolve(null),
      ]);
      await deskSendMediaBytes(
        conversationId,
        file.name || "attachment",
        file.type || "application/octet-stream",
        resolvedType,
        base64,
        dims?.width ?? 0,
        dims?.height ?? 0,
      );
      set({ replyTarget: null });
    } catch (err) {
      const info = extractStructuredError(err);
      const latestFailed = [...get().activeMessages]
        .reverse()
        .find((m) => m.conversationId === conversationId && m.deliveryState === "failed");
      if (latestFailed) {
        const key = latestFailed.clientMsgId || latestFailed.localId;
        set((prev) => ({
          failedMessageErrors: { ...prev.failedMessageErrors, [key]: info },
        }));
      }
      get().showErrorToast?.(err);
    }
  },

  getMediaDownloadUrl: async (mediaId, variant: MediaVariantName = "original") => {
    if (!mediaId.trim()) return null;
    try {
      return await deskGetMediaDownloadUrl(mediaId.trim(), variant);
    } catch {
      return null;
    }
  },

  batchResolveMediaUrls: async (mediaIds, variant: MediaVariantName = "thumbnail") => {
    if (mediaIds.length === 0) return {};
    try {
      return await deskBatchGetMediaDownloadUrls(mediaIds, variant);
    } catch {
      return {};
    }
  },

  revokeMessage: async (conversationId, serverMsgId) => {
    if (!conversationId || !serverMsgId) return;
    try {
      await ChatService.RevokeMessage(conversationId, serverMsgId, "user_revoke");
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  sendTyping: async (conversationId, starting) => {
    if (!conversationId) return;
    await ChatService.SendTyping(conversationId, starting).catch(() => {});
  },

  setConversationPinned: async (conversationId, pinned) => {
    try {
      await ChatService.SetConversationPinned(conversationId, pinned);
      set((prev) => ({
        conversations: sortConversations(
          prev.conversations.map((c) => (c.conversationId === conversationId ? { ...c, pinned } : c)),
        ),
      }));
      get().showToast("info", pinned ? "会话已置顶" : "已取消置顶");
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  setConversationReceiveOpt: async (conversationId, receiveOpt) => {
    try {
      await ChatService.SetConversationReceiveOpt(conversationId, receiveOpt);
      set((prev) => ({
        conversations: prev.conversations.map((c) =>
          c.conversationId === conversationId ? { ...c, receiveOpt } : c,
        ),
      }));
      get().showToast(
        "info",
        receiveOpt === ReceiveOption.RECEIVE
          ? "已恢复正常提醒"
          : receiveOpt === ReceiveOption.DO_NOT_DISTURB
            ? "已开启会话免打扰"
            : "已屏蔽该会话消息",
      );
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  deleteConversation: async (conversationId) => {
    try {
      await ChatService.DeleteConversation(conversationId);
      set((prev) => ({
        conversations: prev.conversations.filter((c) => c.conversationId !== conversationId),
        activeConversationId:
          prev.activeConversationId === conversationId ? "" : prev.activeConversationId,
        activeMessages:
          prev.activeConversationId === conversationId ? [] : prev.activeMessages,
        inspectorOpen: prev.activeConversationId === conversationId ? false : prev.inspectorOpen,
      }));
      get().showToast("info", "已移除该会话");
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  markConversationRead: async (conversationId) => {
    const conv = get().conversations.find((c) => c.conversationId === conversationId);
    if (!conv) return;
    try {
      if (conv.maxSeq > 0) {
        await ChatService.MarkRead(conversationId, conv.maxSeq);
      }
      set((state) => ({
        conversations: state.conversations.map((c) =>
          c.conversationId === conversationId
            ? { ...c, unreadCount: 0, readSeq: Math.max(c.readSeq, c.maxSeq) }
            : c,
        ),
      }));
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  refreshRoster: async () => {
    try {
      const [roster, blacklist] = await Promise.all([
        RosterService.RefreshRoster(),
        RosterService.ListBlacklist().catch(() => get().blacklist),
      ]);
      set({ roster: mapRoster(roster), blacklist: blacklist ?? [] });
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  sendFriendRequest: async (friendUserId, message) => {
    await RosterService.AddFriend(friendUserId.trim(), message.trim());
    await get().refreshRoster();
    get().showToast("info", `已向 ${friendUserId.trim()} 发送好友申请`);
  },

  acceptFriendRequest: async (friendUserId) => {
    await RosterService.AcceptFriendRequest(friendUserId);
    await get().refreshRoster();
    get().showToast("info", `已同意 ${friendUserId} 的好友申请`);
  },

  rejectFriendRequest: async (friendUserId) => {
    await RosterService.RejectFriendRequest(friendUserId);
    await get().refreshRoster();
    get().showToast("info", `已拒绝 ${friendUserId} 的好友申请`);
  },

  cancelFriendRequest: async (friendUserId) => {
    await RosterService.CancelFriendRequest(friendUserId);
    await get().refreshRoster();
    get().showToast("info", `已撤回发往 ${friendUserId} 的好友申请`);
  },

  blockUser: async (targetUserId) => {
    try {
      await RosterService.BlockUser(targetUserId);
      const list = await RosterService.ListBlacklist().catch(() => [
        ...get().blacklist,
        targetUserId,
      ]);
      set({ blacklist: list ?? [] });
      get().showToast("info", `已将 ${targetUserId} 加入黑名单`);
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  unblockUser: async (targetUserId) => {
    try {
      await RosterService.UnblockUser(targetUserId);
      const list = await RosterService.ListBlacklist().catch(() =>
        get().blacklist.filter((id) => id !== targetUserId),
      );
      set({ blacklist: list ?? [] });
      get().showToast("info", `已将 ${targetUserId} 移出黑名单`);
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  createGroup: async (groupName, memberUserIds) => {
    const created = await RosterService.CreateGroup(groupName.trim(), memberUserIds);
    const selfId = get().session?.userId || "";
    const [rawConvs, rawRoster] = await Promise.all([
      ChatService.ListConversations().catch(() => null),
      RosterService.RefreshRoster().catch(() => null),
    ]);
    const convId = buildGroupConversationId(created.groupId);
    const mappedRoster = rawRoster ? mapRoster(rawRoster) : get().roster;
    const mappedConvs = rawConvs
      ? rawConvs.map((c) => mapConversation(c, selfId, mappedRoster))
      : get().conversations;
    const convMap = new Map(mappedConvs.map((c) => [c.conversationId, c]));
    if (!convMap.has(convId)) {
      convMap.set(convId, {
        conversationId: convId,
        conversationType: ChatType.GROUP,
        targetId: created.groupId,
        kind: "group",
        title: created.groupName,
        subtitle: "",
        lastMessagePreview: "群聊已创建",
        lastMessageTime: Date.now(),
        unreadCount: 0,
        pinned: false,
        receiveOpt: ReceiveOption.RECEIVE,
        notification: false,
        readSeq: 0,
        maxSeq: 0,
        peerReadSeq: 0,
        peerDeliveredSeq: 0,
        updatedAt: Date.now(),
      });
    }
    set((prev) => ({
      conversations: sortConversations(Array.from(convMap.values())),
      roster: rawRoster ? mapRoster(rawRoster) : prev.roster,
      createGroupOpen: false,
    }));
    get().showToast("info", `群聊「${created.groupName}」创建成功`);
    await get().selectConversation(convId);
  },

  addGroupMembers: async (groupId, userIds) => {
    await RosterService.AddGroupMembers(groupId, userIds);
    get().showToast("info", `已邀请 ${userIds.length} 位成员入群`);
  },

  removeGroupMembers: async (groupId, userIds) => {
    await RosterService.RemoveGroupMembers(groupId, userIds);
    get().showToast("info", `已移除 ${userIds.length} 位成员`);
  },

  dismissGroup: async (groupId) => {
    await RosterService.DismissGroup(groupId);
    const convId = buildGroupConversationId(groupId);
    set((prev) => ({
      conversations: prev.conversations.filter((c) => c.conversationId !== convId),
      activeConversationId: prev.activeConversationId === convId ? "" : prev.activeConversationId,
      activeMessages: prev.activeConversationId === convId ? [] : prev.activeMessages,
      inspectorOpen: false,
    }));
    get().showToast("info", "群聊已解散");
    await get().refreshRoster();
  },

  getGroupDetail: async (groupId) => {
    const detail = await deskGetGroupDetail(groupId);
    const nextName = detail?.groupName?.trim();
    if (nextName) {
      const convId = buildGroupConversationId(groupId);
      set((prev) => {
        let convChanged = false;
        const nextConvs = prev.conversations.map((c) => {
          if (c.conversationId === convId && c.title !== nextName) {
            convChanged = true;
            return { ...c, title: nextName };
          }
          return c;
        });
        const hasGroup = prev.roster.groups.some((g) => g.groupId === groupId);
        const nextGroups = hasGroup
          ? prev.roster.groups.map((g) =>
              g.groupId === groupId
                ? { ...g, groupName: nextName, avatarUrl: detail.avatarUrl || g.avatarUrl }
                : g,
            )
          : [
              ...prev.roster.groups,
              {
                groupId,
                groupName: nextName,
                avatarUrl: detail.avatarUrl || "",
              },
            ];
        return {
          ...(convChanged ? { conversations: nextConvs } : {}),
          roster: { ...prev.roster, groups: nextGroups },
        };
      });
    }
    return detail;
  },

  listGroupMembers: async (groupId) => deskListGroupMembers(groupId),

  updateGroupInfo: async (groupId, patch) => {
    const updated = await deskUpdateGroupInfo(groupId, patch);
    await get().refreshRoster();
    get().showToast("info", "群资料已更新");
    return updated;
  },

  leaveGroup: async (groupId) => {
    await deskLeaveGroup(groupId);
    const convId = buildGroupConversationId(groupId);
    set((prev) => ({
      conversations: prev.conversations.filter((c) => c.conversationId !== convId),
      activeConversationId: prev.activeConversationId === convId ? "" : prev.activeConversationId,
      activeMessages: prev.activeConversationId === convId ? [] : prev.activeMessages,
      inspectorOpen: false,
    }));
    get().showToast("info", "已退出群聊");
    await get().refreshRoster();
  },

  setGroupMemberRole: async (groupId, userId, roleLevel) => {
    await deskSetGroupMemberRole(groupId, userId, roleLevel);
    get().showToast("info", roleLevel === 3 ? "已设为管理员" : "已取消管理员");
  },

  muteGroupMember: async (groupId, userId, muteSeconds) => {
    await deskMuteGroupMember(groupId, userId, muteSeconds);
    get().showToast("info", muteSeconds > 0 ? "已禁言该成员" : "已解除禁言");
  },

  transferGroupOwner: async (groupId, newOwnerUserId) => {
    await deskTransferGroupOwner(groupId, newOwnerUserId);
    get().showToast("info", `已将群主转让给 ${newOwnerUserId}`);
  },

  updateMyGroupNickname: async (groupId, nickname) => {
    await deskUpdateMyGroupNickname(groupId, nickname);
    get().showToast("info", "群昵称已更新");
  },

  renameGroupBot: async (groupId, botUserId, displayName) => {
    const nextName = displayName.trim();
    if (!nextName) return;
    await deskRenameGroupBot(groupId, botUserId, nextName);
    get().showToast("info", `已重命名为 ${nextName}`);
  },

  deleteGroupBot: async (groupId, botUserId) => {
    const cleanId = botUserId.trim();
    if (!cleanId) return;
    await deskDeleteGroupBot(groupId, cleanId);
    await agentDaemonFetch(`/v1/profiles/${encodeURIComponent(cleanId)}`, {
      method: "DELETE",
    }).catch(() => {});
    get().showToast("info", "已永久删除该 Agent / Bot");
  },

  createAgentThread: async (input) => {
    const selfId = get().session?.userId || "";
    const groupName = `${input.title} ${AGENT_THREAD_MARKER}`;
    const group = await RosterService.CreateGroup(groupName, [input.activeAgentId].filter(Boolean));
    const groupId = (group as { groupId?: string })?.groupId || "";
    if (!groupId) {
      throw new Error("创建 Agent Thread 群失败");
    }
    const conversationId = buildGroupConversationId(groupId);
    const created = await agentDaemonFetch<Record<string, unknown>>("/v1/threads", {
      method: "POST",
      body: JSON.stringify({
        conversationId,
        title: input.title,
        repoRoot: input.repoRoot,
        activeAgentId: input.activeAgentId,
        permissionMode: input.permissionMode,
        useWorktree: input.useWorktree,
        isPersonalThread: true,
        ownerUserId: selfId,
      }),
    });
    const metaMap = normalizeDaemonThreads([created]);
    set((prev) => ({
      agentThreads: { ...(prev.agentThreads || {}), ...metaMap },
      navTab: "agents",
    }));
    await get().openGroupChat(groupId, input.title);
    return conversationId;
  },

  updateAgentThread: async (conversationId, patch) => {
    const updated = await agentDaemonFetch<Record<string, unknown>>(
      `/v1/threads/${encodeURIComponent(conversationId)}`,
      {
        method: "PATCH",
        body: JSON.stringify(patch),
      },
    );
    const metaMap = normalizeDaemonThreads([updated]);
    set((prev) => ({
      agentThreads: { ...(prev.agentThreads || {}), ...metaMap },
    }));
  },

  resetAgentThread: async (conversationId) => {
    await agentDaemonFetch(
      `/v1/threads/${encodeURIComponent(conversationId)}/reset`,
      { method: "POST" },
    );
    get().showToast("info", "已重置 ACP 上下文并清空审批白名单");
  },

  resolveAgentPermission: async (nonce, decision) => {
    const selfId = get().session?.userId || "";
    await agentDaemonFetch(
      `/v1/permissions/${encodeURIComponent(nonce)}`,
      {
        method: "POST",
        body: JSON.stringify({ decision, actorUserId: selfId, isOwner: true }),
      },
    );
  },

  reviewThreadDiff: async (conversationId) => {
    return agentDaemonFetch<AgentDiffSummary>(
      `/v1/threads/${encodeURIComponent(conversationId)}/diff`,
    );
  },

  commitThreadWorktree: async (conversationId, message) => {
    await agentDaemonFetch(
      `/v1/threads/${encodeURIComponent(conversationId)}/commit`,
      {
        method: "POST",
        body: JSON.stringify({ message }),
      },
    );
    get().showToast("info", "已在 Worktree 分支提交");
  },

  mergeThreadWorktree: async (conversationId) => {
    await agentDaemonFetch(
      `/v1/threads/${encodeURIComponent(conversationId)}/merge`,
      { method: "POST" },
    );
    get().showToast("info", "已合并回主工作区");
  },

  cleanupThreadWorktree: async (conversationId, force = false) => {
    await agentDaemonFetch(
      `/v1/threads/${encodeURIComponent(conversationId)}/cleanup`,
      {
        method: "POST",
        body: JSON.stringify({ force }),
      },
    );
    get().showToast("info", "已清理 Worktree");
  },

  updateUserReceiveOpt: async (receiveOpt) => {
    try {
      await SettingsService.UpdateUserReceiveOption(receiveOpt);
      set({ userReceiveOpt: receiveOpt });
      get().showToast("info", "全局消息接收策略已同步到服务端");
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  updateNickname: async (nickname) => {
    await get().updateProfile!({ nickname });
  },

  updateProfile: async (patch) => {
    const updated = await deskUpdateProfile(patch);
    set((prev) => ({
      session: prev.session
        ? {
            ...prev.session,
            nickname: updated.nickname || prev.session.nickname,
            avatarUrl: updated.avatarUrl,
          }
        : null,
    }));
    get().showToast("info", patch.avatarUrl !== undefined && !patch.nickname ? "头像已更新" : "个人资料已更新");
  },

  uploadAvatar: async (file) => {
    const dataBase64 = await fileToBase64(file);
    return deskUploadAvatarBytes(file.name || "avatar.png", file.type || "image/png", dataBase64);
  },

  listOnlineDevices: async () => deskListOnlineDevices(),

  kickoffDevice: async (deviceId) => {
    const clean = deviceId.trim();
    if (!clean) return;
    await SettingsService.KickoffDevice(clean);
    get().showToast("info", `已踢下线设备 ${clean}`);
  },

  kickoffAllDevices: async () => {
    await SettingsService.KickoffAllDevices();
    get().showToast("warn", "已下发全端强制下线指令");
  },

  searchMessages: async (query: string): Promise<SearchMessageHit[]> => {
    const clean = query.trim();
    if (!clean) return [];
    const hits = (await SearchService.SearchMessages(clean, "", 30)) ?? [];
    const convMap = new Map(get().conversations.map((c) => [c.conversationId, c]));
    const locale = normalizeAppLocale(get().preferences.locale);
    const selfId = get().session?.userId || "";
    return hits.map((h, idx) => {
      const conv = convMap.get(h.conversationId);
      const previewType = (h as { previewType?: string }).previewType;
      const displayText =
        resolvePreviewText({
          previewType,
          isSelf: Boolean(selfId && h.senderId === selfId),
          locale,
          fallbackText: h.content,
        }) || h.content;
      return {
        key: `fts-${h.conversationId}-${h.seq}-${h.serverMsgId || idx}`,
        conversationId: h.conversationId,
        title: conv?.title || h.conversationId,
        snippet: `${h.senderLabel || h.senderId}: ${displayText}`,
        timestamp: h.sendTime || 0,
        isGroup: conv?.kind === "group" || h.conversationId.startsWith("g:"),
      };
    });
  },

  getUIDiagnostics: (): UIDiagnostics => {
    const { diagnostics, connectionState, endpoints, session, conversations } = get();
    const deviceId = diagnostics?.deviceId || session?.deviceId || cachedDeviceId || "-";
    return {
      deviceId,
      rows: [
        { label: "TCP State", value: connectionState },
        { label: "Platform", value: diagnostics?.platform || cachedPlatformName },
        { label: "TCP Gateway", value: diagnostics?.tcpAddr || endpoints.tcpAddr || "-", fullWidth: true },
        { label: "HTTP API", value: diagnostics?.apiBaseUrl || endpoints.apiBaseUrl || "-", fullWidth: true },
        { label: "User ID", value: session?.userId || "-" },
        { label: "Device ID", value: deviceId },
        { label: "Conversations", value: String(conversations.length) },
        { label: "SQLite Size", value: formatBytes(diagnostics?.sqliteSizeBytes ?? 0) },
        { label: "Data Dir", value: diagnostics?.dataDir || "-", fullWidth: true },
        { label: "Version", value: diagnostics?.appVersion || "1.0.0" },
        { label: "Transport", value: "TCP Protobuf + SQLite FTS5" },
      ],
    };
  },

  refreshDiagnostics: async () => {
    try {
      const info = await SettingsService.GetDiagnostics();
      set({ diagnostics: info });
    } catch {
      // 忽略诊断拉取失败
    }
  },

  applySessionState: (state, userId) => {
    if (state === "logged_out") {
      set({
        session: null,
        connectionState: "disconnected",
      });
      return;
    }
    set((prev) => ({
      connectionState: mapConnectionState(state),
      session: userId
        ? buildSessionState(userId, prev.session, prev.diagnostics)
        : prev.session,
    }));
    if (state === "connected") {
      const selfId = userId || get().session?.userId || "";
      void ChatService.ListConversations()
        .then((raw) => {
          set((prev) => {
            const nextConversations = sortConversations(
              (raw ?? []).map((c) => mapConversation(c, selfId, prev.roster)),
            );
            const activeConv = prev.activeConversationId
              ? nextConversations.find((c) => c.conversationId === prev.activeConversationId)
              : undefined;
            const nextActiveMessages = activeConv
              ? applyWatermarksToMessages(
                  prev.activeMessages,
                  selfId,
                  activeConv.peerDeliveredSeq,
                  activeConv.peerReadSeq,
                )
              : prev.activeMessages;
            return {
              conversations: nextConversations,
              activeMessages: nextActiveMessages,
            };
          });
          const activeId = get().activeConversationId;
          if (activeId) {
            void ChatService.OpenConversation(activeId, 60)
              .then((rawMsgs) => {
                if (get().activeConversationId !== activeId) return;
                const conv = get().conversations.find((c) => c.conversationId === activeId);
                const mapped = (rawMsgs ?? []).map((m) => mapMessage(m, selfId));
                set((prev) => ({
                  activeMessages: trimMessageWindow(
                    mergeMessages(
                      prev.activeMessages,
                      mapped,
                      selfId,
                      conv?.peerDeliveredSeq ?? 0,
                      conv?.peerReadSeq ?? 0,
                    ),
                  ),
                }));
              })
              .catch(() => {});
          }
        })
        .catch(() => {});
    }
  },

  applyChatBatch: (batch) => {
    const { preferences, userReceiveOpt, conversations: prevConvs, session } = get();
    const selfId = session?.userId || "";

    let shouldChime = false;
    if (batch.messagesByConv && preferences.soundEnabled && userReceiveOpt === ReceiveOption.RECEIVE) {
      const convMap = new Map(prevConvs.map((c) => [c.conversationId, c]));
      for (const [cid, list] of Object.entries(batch.messagesByConv)) {
        const conv = convMap.get(cid);
        if (conv && conv.receiveOpt !== ReceiveOption.RECEIVE) continue;
        if ((list ?? []).some((m) => !m.self && !m.revoked)) {
          shouldChime = true;
          break;
        }
      }
    }

    set((prev) => {
      let conversations = prev.conversations;
      if (batch.conversations && batch.conversations.length > 0) {
        const map = new Map(conversations.map((c) => [c.conversationId, c]));
        for (const item of batch.conversations) {
          const mapped = mapConversation(item, selfId, prev.roster);
          if (!isNotificationConversation(mapped)) {
            const existing = map.get(mapped.conversationId);
            map.set(
              mapped.conversationId,
              existing
                ? {
                    ...mapped,
                    peerDeliveredSeq: Math.max(existing.peerDeliveredSeq, mapped.peerDeliveredSeq),
                    peerReadSeq: Math.max(existing.peerReadSeq, mapped.peerReadSeq),
                  }
                : mapped,
            );
          }
        }
        conversations = sortConversations(Array.from(map.values()));
      }

      let activeConversationId = prev.activeConversationId;
      let activeMessages = prev.activeMessages;
      let failedMessageErrors = prev.failedMessageErrors;

      if (batch.removedConversations && batch.removedConversations.length > 0) {
        const removed = new Set(batch.removedConversations);
        conversations = conversations.filter((c) => !removed.has(c.conversationId));
        if (removed.has(activeConversationId)) {
          activeConversationId = "";
          activeMessages = [];
        }
      }

      const activeConv = activeConversationId
        ? conversations.find((c) => c.conversationId === activeConversationId)
        : undefined;
      let effectivePeerDelivered = activeConv?.peerDeliveredSeq ?? 0;
      let effectivePeerRead = activeConv?.peerReadSeq ?? 0;

      if (batch.deliveryUpdates?.length) {
        const deliveryMaxByConv = new Map<string, number>();
        for (const d of batch.deliveryUpdates) {
          if (!d.ConversationID || d.RecipientID === selfId || d.DeliveredSeq <= 0) continue;
          deliveryMaxByConv.set(
            d.ConversationID,
            Math.max(deliveryMaxByConv.get(d.ConversationID) ?? 0, d.DeliveredSeq),
          );
        }
        if (deliveryMaxByConv.size > 0) {
          conversations = conversations.map((c) => {
            const nextSeq = deliveryMaxByConv.get(c.conversationId) ?? 0;
            return nextSeq > c.peerDeliveredSeq ? { ...c, peerDeliveredSeq: nextSeq } : c;
          });
          if (activeConversationId && deliveryMaxByConv.has(activeConversationId)) {
            effectivePeerDelivered = Math.max(
              effectivePeerDelivered,
              deliveryMaxByConv.get(activeConversationId)!,
            );
          }
        }
      }

      if (batch.readUpdates?.length) {
        const readMaxByConv = new Map<string, number>();
        for (const r of batch.readUpdates) {
          if (!r.ConversationID || r.ReaderID === selfId || r.ReadSeq <= 0) continue;
          readMaxByConv.set(
            r.ConversationID,
            Math.max(readMaxByConv.get(r.ConversationID) ?? 0, r.ReadSeq),
          );
        }
        if (readMaxByConv.size > 0) {
          conversations = conversations.map((c) => {
            const nextSeq = readMaxByConv.get(c.conversationId) ?? 0;
            return nextSeq > c.peerReadSeq ? { ...c, peerReadSeq: nextSeq } : c;
          });
          if (activeConversationId && readMaxByConv.has(activeConversationId)) {
            effectivePeerRead = Math.max(
              effectivePeerRead,
              readMaxByConv.get(activeConversationId)!,
            );
          }
        }
      }

      if (activeConversationId && batch.messagesByConv?.[activeConversationId]) {
        const incoming = (batch.messagesByConv[activeConversationId] ?? []).map((m) =>
          mapMessage(m, selfId),
        );
        for (const m of incoming) {
          if (m.deliveryState === "failed" && (m.errorCode || m.errorReason)) {
            const info = extractStructuredError({
              code: m.errorCode ?? 0,
              trustedMessage: m.errorReason,
              kind: m.errorCode ? "platform" : "unknown",
            });
            const nextErrors = { ...(failedMessageErrors ?? {}) };
            if (m.clientMsgId) nextErrors[m.clientMsgId] = info;
            if (m.serverMsgId) nextErrors[m.serverMsgId] = info;
            nextErrors[m.localId] = info;
            failedMessageErrors = nextErrors;
          }
        }
        activeMessages = trimMessageWindow(
          mergeMessages(
            activeMessages,
            incoming,
            selfId,
            effectivePeerDelivered,
            effectivePeerRead,
          ),
        );
      } else if (activeConversationId && (effectivePeerDelivered > 0 || effectivePeerRead > 0)) {
        activeMessages = applyWatermarksToMessages(
          activeMessages,
          selfId,
          effectivePeerDelivered,
          effectivePeerRead,
        );
      }

      const rawBatch = batch as ChatBatchEvent & {
        sendRejections?: Array<{
          conversationId?: string;
          serverMsgId?: string;
          clientMsgId?: string;
          senderId?: string;
          code?: number;
          permission?: string;
          reason?: string;
        }>;
      };
      if (rawBatch.sendRejections?.length) {
        const nextErrors = { ...(failedMessageErrors ?? {}) };
        for (const rej of rawBatch.sendRejections) {
          if (rej.senderId && selfId && rej.senderId !== selfId) continue;
          const info = extractStructuredError({
            code: rej.code ?? 0,
            trustedMessage: rej.reason || rej.permission,
            kind: (rej.code ?? 0) > 0 ? "platform" : "unknown",
          });
          if (rej.clientMsgId) nextErrors[rej.clientMsgId] = info;
          if (rej.serverMsgId) nextErrors[rej.serverMsgId] = info;
        }
        failedMessageErrors = nextErrors;
      }

      return {
        conversations,
        activeConversationId,
        activeMessages,
        failedMessageErrors,
      };
    });

    const rawBatchForToast = batch as ChatBatchEvent & {
      sendRejections?: Array<{
        senderId?: string;
        code?: number;
        permission?: string;
        reason?: string;
      }>;
    };
    if (rawBatchForToast.sendRejections?.length) {
      for (const rej of rawBatchForToast.sendRejections) {
        if (rej.senderId && selfId && rej.senderId !== selfId) continue;
        get().showErrorToast?.(
          {
            code: rej.code ?? 0,
            trustedMessage: rej.reason || rej.permission,
            kind: (rej.code ?? 0) > 0 ? "platform" : "unknown",
          },
          "MSG_SEND_FAILED",
        );
      }
    }

    if (shouldChime) {
      playSubtleChime();
    }

    const activeId = get().activeConversationId;
    const incomingForActive = activeId ? batch.messagesByConv?.[activeId] : undefined;
    if (
      activeId &&
      incomingForActive &&
      incomingForActive.length > 0 &&
      typeof document !== "undefined" &&
      document.visibilityState === "visible"
    ) {
      const maxSeq = incomingForActive.reduce((max, m) => (m.seq > max ? m.seq : max), 0);
      if (maxSeq > 0) {
        void ChatService.MarkRead(activeId, maxSeq).catch(() => {});
      }
    }
  },

  applyTyping: (ev) => {
    set((prev) => {
      const next = { ...prev.typingByConv };
      if (ev.cleared || !ev.senderId) {
        delete next[ev.conversationId];
      } else {
        next[ev.conversationId] = {
          senderId: ev.senderId,
          senderLabel: ev.senderLabel || ev.senderId,
          expiresAt: ev.expiresAt || Date.now() + 4000,
        };
      }
      return { typingByConv: next };
    });
  },

  applyRoster: (roster) =>
    set((prev) => {
      const mappedRoster = mapRoster(roster);
      const friendNameMap = new Map(
        mappedRoster.friends
          .filter((f) => f.displayName && f.displayName !== f.userId)
          .map((f) => [f.userId, f.displayName]),
      );
      const conversations = prev.conversations.map((c) => ({
        ...c,
        title: resolveConversationDisplayTitle(
          c.title,
          c.conversationId,
          c.targetId,
          c.kind,
          mappedRoster,
        ),
      }));
      const activeMessages = prev.activeMessages.map((m) => {
        const better = friendNameMap.get(m.senderId);
        if (better && m.senderName !== better) {
          return { ...m, senderName: better };
        }
        return m;
      });
      return { roster: mappedRoster, conversations, activeMessages };
    }),

  applyForceLogout: (ev) => {
    set({
      session: null,
      connectionState: "disconnected",
      conversations: [],
      activeConversationId: "",
      activeMessages: [],
      typingByConv: {},
      draftsByConv: {},
      replyTarget: null,
      roster: emptyRoster,
      blacklist: [],
      searchOpen: false,
      inspectorOpen: false,
      createGroupOpen: false,
      addFriendOpen: false,
      forceLogoutNotice: `账号已在其他设备下线（原因: ${ev.reason || "forced_logout"}），本地历史库已安全保留。`,
    });
  },
}));
