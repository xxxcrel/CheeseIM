/**
 * Webview <-> Host Protocol v1 contracts and strict runtime validators.
 *
 * Pure ECMAScript/TypeScript only: MUST NOT import vscode, react, node:*,
 * @cheeseim/sdk, or credential/secret types.
 */

export const PROTOCOL_VERSION = 1 as const;
export const MAX_EVENT_PAYLOAD_BYTES = 128 * 1024;
export const MAX_HOST_PAYLOAD_BYTES = 10 * 1024 * 1024;
export const MAX_DRAFT_CHARS = 32768;
export const MAX_ID_LENGTH = 256;

export type ViewKind = "conversations" | "chat" | "sideChat" | "settings";

export type SendKeyMode = "enter" | "mod+enter";
export type DensityMode = "comfortable" | "compact";

export interface ReplyToPayload {
  serverMsgId: string;
  preview: string;
}

export interface SettingsDeviceProjection {
  deviceId: string;
  platformName: string;
  connectedAt: number;
  lastActiveTime: number;
  current: boolean;
}

export interface SettingsDiagnosticRow {
  label: string;
  value: string;
  fullWidth?: boolean;
}

export interface SettingsStatePayload {
  userId?: string;
  displayName?: string;
  avatarDataUrl?: string;
  deviceId?: string;
  sendKey: SendKeyMode;
  density: DensityMode;
  receiveOpt: 0 | 1 | 2;
  devices: SettingsDeviceProjection[];
  diagnostics: SettingsDiagnosticRow[];
  loading: boolean;
  saving?: boolean;
  error?: string;
  notice?: string;
}

export type ConnectionPhase =
  | "signed_out"
  | "connecting"
  | "authenticating"
  | "connected"
  | "reconnecting"
  | "disconnected"
  | "auth_error";

export type MessageDeliveryState =
  | "sending"
  | "broker_accepted"
  | "sent"
  | "committed"
  | "delivered"
  | "read"
  | "failed";

export type HostErrorAction =
  | "retry"
  | "signIn"
  | "openSettings"
  | "clearFilter"
  | "dismiss";

export type UiActionKind =
  | "signIn"
  | "signOut"
  | "openSettings"
  | "openSettingsPanel"
  | "openVscodeSettings"
  | "reconnect"
  | "changeAvatar"
  | "manageProjectGroups"
  | "openSideChat"
  | "refreshConversations"
  | "refreshRoster"
  | "addFriend"
  | "createGroup"
  | "createAgentThread"
  | "sendAttachment"
  | "shareCommit"
  | "shareDiff"
  | "shareLog"
  | "clearFilters";

export type AttachmentKind = "image" | "voice" | "video" | "file";
export type AttachmentMediaVariant = "thumbnail" | "original";

export interface AttachmentProjection {
  kind: AttachmentKind;
  attachmentId: string;
  fileName?: string;
  mimeType?: string;
  fileSize?: number;
  width?: number;
  height?: number;
  durationMs?: number;
}

export interface AttachmentMediaPayload {
  localId: string;
  attachmentId: string;
  mimeType: string;
  dataUrl?: string;
  error?: string;
}

export type FriendRequestActionKind = "accept" | "reject" | "cancel";

export type ConversationActionKind =
  | "blockPeer"
  | "unblockPeer"
  | "deleteConversation"
  | "leaveGroup"
  | "dismissGroup"
  | "inviteGroupMembers"
  | "editGroupNotice"
  | "editMyGroupNick"
  | "toggleProjectBind"
  | "toggleDefaultProject"
  | "attachLocalAgent";

export type GroupMemberActionKind =
  | "setAdmin"
  | "unsetAdmin"
  | "mute"
  | "unmute"
  | "kick"
  | "rename"
  | "deleteBot";

export interface GroupDetailProjection {
  groupId: string;
  groupName: string;
  notification?: string;
  introduction?: string;
  memberCount: number;
  myRoleLevel: number;
  ownerUserId?: string;
}

export interface GroupMemberProjection {
  userId: string;
  displayName: string;
  roleLevel: number;
  muted: boolean;
  avatarDataUrl?: string;
}

export interface ConversationDetailPayload {
  conversationId: string;
  kind: "direct" | "group";
  targetId: string;
  title: string;
  pinned: boolean;
  receiveOpt: 0 | 1 | 2;
  maxSeq: number;
  readSeq: number;
  peerDeliveredSeq: number;
  peerReadSeq: number;
  dismissed?: boolean;
  blocked?: boolean;
  isProjectGroup: boolean;
  isDefaultProjectGroup: boolean;
  groupDetail?: GroupDetailProjection;
  members?: GroupMemberProjection[];
  loading: boolean;
  error?: string;
}

export interface FriendProjection {
  userId: string;
  displayName: string;
  pinned: boolean;
}

export interface FriendRequestProjection {
  fromUserId: string;
  toUserId: string;
  requestMessage: string;
  status: number;
  createTime: number;
}

export interface GroupProjection {
  groupId: string;
  groupName: string;
}

export interface RosterPayload {
  friends: FriendProjection[];
  incomingRequests: FriendRequestProjection[];
  outgoingRequests: FriendRequestProjection[];
  groups: GroupProjection[];
  loading: boolean;
}

export interface SessionStatusPayload {
  phase: ConnectionPhase;
  userId?: string;
  displayName?: string;
  apiBaseUrl?: string;
  wsUrl?: string;
  endpointsConfigured: boolean;
  workspaceTrusted: boolean;
  gitAvailable: boolean;
  activeProjectLabel?: string;
  activeRepoKey?: string;
  boundGroupIds: string[];
  defaultGroupId?: string | null;
  unreadTotal: number;
  errorMessage?: string;
  canRetry?: boolean;
  sendKey?: SendKeyMode;
  density?: DensityMode;
  /** 同一账号代次内省略表示沿用，null 表示清除。 */
  avatarDataUrl?: string | null;
  trustedHostingDomains?: string[];
  trustedBotUserIds?: string[];
}

export interface ConversationProjection {
  conversationId: string;
  kind: "direct" | "group";
  title: string;
  targetId: string;
  lastMessagePreview: string;
  lastMessageTime: number;
  unreadCount: number;
  pinned: boolean;
  receiveOpt?: 0 | 1 | 2;
  isProjectGroup: boolean;
  isDefaultProjectGroup: boolean;
}

export interface MessageProjection {
  localId: string;
  serverMsgId?: string;
  clientMsgId?: string;
  conversationId: string;
  senderId: string;
  senderName: string;
  seq: number;
  sendTime: number;
  text: string;
  deliveryState: MessageDeliveryState;
  isSelf: boolean;
  revoked: boolean;
  revokeOperatorName?: string;
  failReason?: string;
  canRetry: boolean;
  attachment?: AttachmentProjection;
  replyToMsgId?: string;
  replyToPreview?: string;
}

export interface RedactionSummaryItem {
  category: string;
  count: number;
}

export interface SharePreviewProjection {
  previewId: string;
  kind: "code" | "commit" | "diff" | "log";
  targetConversationId: string;
  targetKind: "direct" | "group";
  targetName: string;
  targetId: string;
  finalText: string;
  byteLength: number;
  maxBytes: number;
  badge: string;
  redactionSummary?: RedactionSummaryItem[];
  hasAmbiguityWarning?: boolean;
}

export interface HostErrorPayload {
  requestId?: string;
  code: string;
  message: string;
  actions: HostErrorAction[];
}

export interface WebviewMessageBase<T extends string, P> {
  v: typeof PROTOCOL_VERSION;
  type: T;
  requestId: string;
  epoch: number;
  binding: number;
  payload: P;
}

export type ReadyMessage = WebviewMessageBase<
  "ready",
  { viewKind: ViewKind; supportedVersion: typeof PROTOCOL_VERSION }
>;
export type OpenMessage = WebviewMessageBase<"open", { conversationId: string }>;
export type OpenDirectMessage = WebviewMessageBase<
  "openDirect",
  { targetUserId: string; title?: string }
>;
export type OpenGroupMessage = WebviewMessageBase<
  "openGroup",
  { groupId: string; groupName?: string }
>;
export type FriendRequestActionMessage = WebviewMessageBase<
  "friendRequestAction",
  { action: FriendRequestActionKind; friendUserId: string }
>;
export type OlderMessage = WebviewMessageBase<"older", { earliestSeq: number }>;
export type DraftMessage = WebviewMessageBase<
  "draft",
  { draftVersion: number; text: string }
>;
export type SendTextMessage = WebviewMessageBase<
  "sendText",
  { draftVersion: number; replyTo?: ReplyToPayload }
>;
export type CopyTextMessage = WebviewMessageBase<
  "copyText",
  { text: string }
>;
export type RevokeMessage = WebviewMessageBase<
  "revokeMessage",
  { conversationId: string; serverMsgId: string }
>;
export type LoadSettingsStateMessage = WebviewMessageBase<
  "loadSettingsState",
  Record<string, never>
>;
export type UpdateProfileMessage = WebviewMessageBase<
  "updateProfile",
  { nickname?: string }
>;
export type UpdateSettingsMessage = WebviewMessageBase<
  "updateSettings",
  { sendKey?: SendKeyMode; density?: DensityMode; receiveOpt?: 0 | 1 | 2 }
>;
export type DeviceActionMessage = WebviewMessageBase<
  "deviceAction",
  { action: "refresh" | "kickoff" | "kickoffAll"; deviceId?: string }
>;
export type OpenExternalLinkMessage = WebviewMessageBase<
  "openExternalLink",
  { url: string }
>;
export type OpenFileLinkMessage = WebviewMessageBase<
  "openFileLink",
  { path: string; line?: number; endLine?: number }
>;
export type ReviewAgentChangesMessage = WebviewMessageBase<
  "reviewAgentChanges",
  { paths: string[] }
>;
export type AgentPermissionMode = "plan" | "ask" | "auto";

export interface AgentThreadMetaPayload {
  conversationId: string;
  title: string;
  repoRoot: string;
  worktreePath?: string;
  branchName?: string;
  activeAgentId: string;
  permissionMode: AgentPermissionMode;
  useWorktree?: boolean;
}

export interface LiveAgentTurnPayload {
  taskId: string;
  conversationId: string;
  agentName: string;
  streamingText: string;
  steps: Array<{ kind: string; label: string }>;
  pendingPermission?: {
    nonce: string;
    toolName: string;
    summary: string;
  };
  status: "running" | "waiting_approval" | "succeeded" | "failed" | "cancelled";
}

export interface AgentWorkbenchMessage extends HostMessageBase<
  "agentWorkbench",
  {
    threads: AgentThreadMetaPayload[];
    liveTurns: LiveAgentTurnPayload[];
    daemonConnected: boolean;
    hostKind?: "cheesedesk" | "cheeseagentd";
  }
> {}

export type UpdateAgentThreadMessage = WebviewMessageBase<
  "updateAgentThread",
  {
    conversationId: string;
    activeAgentId?: string;
    permissionMode?: AgentPermissionMode;
    useWorktree?: boolean;
  }
>;
export type ResetAgentThreadMessage = WebviewMessageBase<
  "resetAgentThread",
  { conversationId: string }
>;
export type ResolveAgentPermissionMessage = WebviewMessageBase<
  "resolveAgentPermission",
  { nonce: string; decision: "once" | "session" | "deny" }
>;
export type ThreadWorktreeActionMessage = WebviewMessageBase<
  "threadWorktreeAction",
  { conversationId: string; action: "commit" | "merge" | "cleanup" | "diff"; message?: string; force?: boolean }
>;
export type ManageTrustedBotMessage = WebviewMessageBase<
  "manageTrustedBot",
  { action: "add" | "remove"; botUserId: string }
>;
export type AgentCommandMessage = WebviewMessageBase<
  "agentCommand",
  { command: string; replyToMsgId?: string }
>;
export type RetryMessage = WebviewMessageBase<"retry", { clientMsgId: string }>;
export type FocusMessage = WebviewMessageBase<"focus", { focused: boolean }>;
export type AtBottomMessage = WebviewMessageBase<
  "atBottom",
  { atBottom: boolean; renderedMaxSeq: number; revision: number }
>;
export type CancelPreviewMessage = WebviewMessageBase<
  "cancelPreview",
  { previewId: string }
>;
export type LocateMessage = WebviewMessageBase<
  "locate",
  { serverMsgId?: string; localId: string }
>;
export type LoadAttachmentMediaMessage = WebviewMessageBase<
  "loadAttachmentMedia",
  { localId: string; serverMsgId?: string; variant?: AttachmentMediaVariant }
>;
export type DownloadAttachmentMessage = WebviewMessageBase<
  "downloadAttachment",
  { localId: string; serverMsgId?: string }
>;
export type UiActionMessage = WebviewMessageBase<
  "uiAction",
  { action: UiActionKind }
>;
export type LogPreviewEditMessage = WebviewMessageBase<
  "logPreviewEdit",
  { previewId: string; editedText: string }
>;
export type LoadConversationDetailMessage = WebviewMessageBase<
  "loadConversationDetail",
  Record<string, never>
>;
export type UpdateConversationPrefMessage = WebviewMessageBase<
  "updateConversationPref",
  { pinned?: boolean; recvMsgOpt?: 0 | 1 | 2 }
>;
export type ConversationActionMessage = WebviewMessageBase<
  "conversationAction",
  { action: ConversationActionKind }
>;
export type GroupMemberActionMessage = WebviewMessageBase<
  "groupMemberAction",
  { action: GroupMemberActionKind; userId: string }
>;

export type WebviewToHostMessage =
  | ReadyMessage
  | OpenMessage
  | OpenDirectMessage
  | OpenGroupMessage
  | FriendRequestActionMessage
  | OlderMessage
  | DraftMessage
  | SendTextMessage
  | RetryMessage
  | FocusMessage
  | AtBottomMessage
  | CancelPreviewMessage
  | LocateMessage
  | LoadAttachmentMediaMessage
  | DownloadAttachmentMessage
  | UiActionMessage
  | LogPreviewEditMessage
  | LoadConversationDetailMessage
  | UpdateConversationPrefMessage
  | ConversationActionMessage
  | GroupMemberActionMessage
  | CopyTextMessage
  | RevokeMessage
  | LoadSettingsStateMessage
  | UpdateProfileMessage
  | UpdateSettingsMessage
  | DeviceActionMessage
  | OpenExternalLinkMessage
  | OpenFileLinkMessage
  | ReviewAgentChangesMessage
  | UpdateAgentThreadMessage
  | ResetAgentThreadMessage
  | ResolveAgentPermissionMessage
  | ThreadWorktreeActionMessage
  | ManageTrustedBotMessage
  | AgentCommandMessage;

export interface HostMessageBase<T extends string, P> {
  v: typeof PROTOCOL_VERSION;
  type: T;
  epoch: number;
  binding: number;
  revision: number;
  payload: P;
}

export type SessionStatusMessage = HostMessageBase<
  "sessionStatus",
  SessionStatusPayload
>;
export type ConversationsMessage = HostMessageBase<
  "conversations",
  {
    items: ConversationProjection[];
    loading: boolean;
    error?: string;
    activeConversationId?: string;
  }
>;
export type RosterMessage = HostMessageBase<"roster", RosterPayload>;
export type MessagesMessage = HostMessageBase<
  "messages",
  {
    conversationId: string;
    title: string;
    kind: "direct" | "group";
    targetId: string;
    items: MessageProjection[];
    hasMore: boolean;
    reachedLocalLimit: boolean;
    loadingOlder: boolean;
    olderError?: string;
    anchorLocalId?: string;
  }
>;
export type DraftChangedMessage = HostMessageBase<
  "draftChanged",
  {
    conversationId: string;
    draftVersion: number;
    text: string;
    editable: boolean;
    conflict?: boolean;
  }
>;
export type SharePreviewMessage = HostMessageBase<
  "sharePreview",
  { preview: SharePreviewProjection | null }
>;
export type AttachmentMediaMessage = HostMessageBase<
  "attachmentMedia",
  AttachmentMediaPayload
>;
export type ConversationDetailMessage = HostMessageBase<
  "conversationDetail",
  ConversationDetailPayload
>;
export type SettingsStateMessage = HostMessageBase<
  "settingsState",
  SettingsStatePayload
>;
export type HostErrorMessage = HostMessageBase<"error", HostErrorPayload>;

export type HostToWebviewMessage =
  | SessionStatusMessage
  | ConversationsMessage
  | RosterMessage
  | MessagesMessage
  | DraftChangedMessage
  | SharePreviewMessage
  | AttachmentMediaMessage
  | ConversationDetailMessage
  | SettingsStateMessage
  | AgentWorkbenchMessage
  | HostErrorMessage;

export type ParseResult<T> =
  | { ok: true; value: T }
  | { ok: false; reason: string };

const utf8Encoder = new TextEncoder();

const VIEW_KINDS: ReadonlySet<string> = new Set<ViewKind>([
  "conversations",
  "chat",
  "sideChat",
  "settings",
]);

const SEND_KEY_MODES: ReadonlySet<string> = new Set<SendKeyMode>([
  "enter",
  "mod+enter",
]);

const DENSITY_MODES: ReadonlySet<string> = new Set<DensityMode>([
  "comfortable",
  "compact",
]);

const DEVICE_ACTIONS: ReadonlySet<string> = new Set([
  "refresh",
  "kickoff",
  "kickoffAll",
]);

const CONNECTION_PHASES: ReadonlySet<string> = new Set<ConnectionPhase>([
  "signed_out",
  "connecting",
  "authenticating",
  "connected",
  "reconnecting",
  "disconnected",
  "auth_error",
]);

const DELIVERY_STATES: ReadonlySet<string> = new Set<MessageDeliveryState>([
  "sending",
  "broker_accepted",
  "sent",
  "committed",
  "delivered",
  "read",
  "failed",
]);

const ERROR_ACTIONS: ReadonlySet<string> = new Set<HostErrorAction>([
  "retry",
  "signIn",
  "openSettings",
  "clearFilter",
  "dismiss",
]);

const UI_ACTIONS: ReadonlySet<string> = new Set<UiActionKind>([
  "signIn",
  "signOut",
  "openSettings",
  "openSettingsPanel",
  "openVscodeSettings",
  "reconnect",
  "changeAvatar",
  "manageProjectGroups",
  "openSideChat",
  "refreshConversations",
  "refreshRoster",
  "addFriend",
  "createGroup",
  "createAgentThread",
  "sendAttachment",
  "shareCommit",
  "shareDiff",
  "shareLog",
  "clearFilters",
]);

const ATTACHMENT_KINDS: ReadonlySet<string> = new Set<AttachmentKind>([
  "image",
  "voice",
  "video",
  "file",
]);

const ATTACHMENT_VARIANTS: ReadonlySet<string> = new Set<AttachmentMediaVariant>([
  "thumbnail",
  "original",
]);

const FRIEND_REQUEST_ACTIONS: ReadonlySet<string> = new Set<FriendRequestActionKind>([
  "accept",
  "reject",
  "cancel",
]);

const CONVERSATION_ACTIONS: ReadonlySet<string> = new Set<ConversationActionKind>([
  "blockPeer",
  "unblockPeer",
  "deleteConversation",
  "leaveGroup",
  "dismissGroup",
  "inviteGroupMembers",
  "editGroupNotice",
  "editMyGroupNick",
  "toggleProjectBind",
  "toggleDefaultProject",
  "attachLocalAgent",
]);

const GROUP_MEMBER_ACTIONS: ReadonlySet<string> = new Set<GroupMemberActionKind>([
  "setAdmin",
  "unsetAdmin",
  "mute",
  "unmute",
  "kick",
  "rename",
  "deleteBot",
]);

const RECEIVE_OPTS: ReadonlySet<number> = new Set([0, 1, 2]);

const SHARE_KINDS: ReadonlySet<string> = new Set(["code", "commit", "diff", "log"]);
const CONVERSATION_KINDS: ReadonlySet<string> = new Set(["direct", "group"]);

const WEBVIEW_ENVELOPE_KEYS = new Set([
  "v",
  "type",
  "requestId",
  "epoch",
  "binding",
  "payload",
]);

const HOST_ENVELOPE_KEYS = new Set([
  "v",
  "type",
  "epoch",
  "binding",
  "revision",
  "payload",
]);

function isPlainObject(value: unknown): value is Record<string, unknown> {
  if (typeof value !== "object" || value === null || Array.isArray(value)) {
    return false;
  }
  const proto = Object.getPrototypeOf(value);
  return proto === Object.prototype || proto === null;
}

function hasOnlyKeys(
  obj: Record<string, unknown>,
  allowed: ReadonlySet<string>,
): string | null {
  for (const key of Object.keys(obj)) {
    if (!allowed.has(key)) {
      return `unexpected key "${key}"`;
    }
  }
  return null;
}

function isSafeNonNegativeInt(value: unknown): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
}

function isBoundedNonEmptyString(
  value: unknown,
  maxLen: number = MAX_ID_LENGTH,
): value is string {
  return (
    typeof value === "string" &&
    value.length > 0 &&
    value.length <= maxLen
  );
}

function isOptionalBoundedString(
  obj: Record<string, unknown>,
  key: string,
  maxLen: number = MAX_ID_LENGTH,
): boolean {
  if (!(key in obj) || obj[key] === undefined) {
    return true;
  }
  return typeof obj[key] === "string" && obj[key].length <= maxLen;
}

function isOptionalNonEmptyBoundedString(
  obj: Record<string, unknown>,
  key: string,
  maxLen: number = MAX_ID_LENGTH,
): boolean {
  if (!(key in obj) || obj[key] === undefined) {
    return true;
  }
  return isBoundedNonEmptyString(obj[key], maxLen);
}

function isOptionalBoolean(
  obj: Record<string, unknown>,
  key: string,
): boolean {
  if (!(key in obj) || obj[key] === undefined) {
    return true;
  }
  return typeof obj[key] === "boolean";
}

function checkSerializedByteSize(raw: unknown, maxBytes: number): string | null {
  let serialized: string;
  try {
    serialized = JSON.stringify(raw);
  } catch {
    return "payload is not JSON-serializable";
  }
  if (typeof serialized !== "string") {
    return "payload is not JSON-serializable";
  }
  const bytes = utf8Encoder.encode(serialized).byteLength;
  if (bytes > maxBytes) {
    return `payload exceeds max byte limit (${bytes} > ${maxBytes})`;
  }
  return null;
}

function fail(reason: string): { ok: false; reason: string } {
  return { ok: false, reason };
}

export function parseWebviewToHostMessage(
  raw: unknown,
): ParseResult<WebviewToHostMessage> {
  if (!isPlainObject(raw)) {
    return fail("message must be a plain object");
  }
  const extraKey = hasOnlyKeys(raw, WEBVIEW_ENVELOPE_KEYS);
  if (extraKey) {
    return fail(`invalid envelope: ${extraKey}`);
  }
  if (raw.v !== PROTOCOL_VERSION) {
    return fail(`unsupported protocol version: ${String(raw.v)}`);
  }
  if (typeof raw.type !== "string") {
    return fail("message type must be a string");
  }
  if (!isBoundedNonEmptyString(raw.requestId, MAX_ID_LENGTH)) {
    return fail("requestId must be a non-empty bounded string");
  }
  if (!isSafeNonNegativeInt(raw.epoch)) {
    return fail("epoch must be a safe non-negative integer");
  }
  if (!isSafeNonNegativeInt(raw.binding)) {
    return fail("binding must be a safe non-negative integer");
  }
  if (!isPlainObject(raw.payload)) {
    return fail("payload must be a plain object");
  }

  const sizeErr = checkSerializedByteSize(raw, MAX_EVENT_PAYLOAD_BYTES);
  if (sizeErr) {
    return fail(sizeErr);
  }

  const p = raw.payload;

  switch (raw.type) {
    case "ready": {
      const err = hasOnlyKeys(p, new Set(["viewKind", "supportedVersion"]));
      if (err) return fail(`ready payload: ${err}`);
      if (typeof p.viewKind !== "string" || !VIEW_KINDS.has(p.viewKind)) {
        return fail("ready payload: invalid viewKind");
      }
      if (p.supportedVersion !== PROTOCOL_VERSION) {
        return fail("ready payload: unsupported supportedVersion");
      }
      return { ok: true, value: raw as unknown as ReadyMessage };
    }

    case "open": {
      const err = hasOnlyKeys(p, new Set(["conversationId"]));
      if (err) return fail(`open payload: ${err}`);
      if (!isBoundedNonEmptyString(p.conversationId)) {
        return fail("open payload: invalid conversationId");
      }
      return { ok: true, value: raw as unknown as OpenMessage };
    }

    case "openDirect": {
      const err = hasOnlyKeys(p, new Set(["targetUserId", "title"]));
      if (err) return fail(`openDirect payload: ${err}`);
      if (!isBoundedNonEmptyString(p.targetUserId)) {
        return fail("openDirect payload: invalid targetUserId");
      }
      if (!isOptionalBoundedString(p, "title", 1024)) {
        return fail("openDirect payload: invalid title");
      }
      return { ok: true, value: raw as unknown as OpenDirectMessage };
    }

    case "openGroup": {
      const err = hasOnlyKeys(p, new Set(["groupId", "groupName"]));
      if (err) return fail(`openGroup payload: ${err}`);
      if (!isBoundedNonEmptyString(p.groupId)) {
        return fail("openGroup payload: invalid groupId");
      }
      if (!isOptionalBoundedString(p, "groupName", 1024)) {
        return fail("openGroup payload: invalid groupName");
      }
      return { ok: true, value: raw as unknown as OpenGroupMessage };
    }

    case "friendRequestAction": {
      const err = hasOnlyKeys(p, new Set(["action", "friendUserId"]));
      if (err) return fail(`friendRequestAction payload: ${err}`);
      if (typeof p.action !== "string" || !FRIEND_REQUEST_ACTIONS.has(p.action)) {
        return fail("friendRequestAction payload: invalid action");
      }
      if (!isBoundedNonEmptyString(p.friendUserId)) {
        return fail("friendRequestAction payload: invalid friendUserId");
      }
      return { ok: true, value: raw as unknown as FriendRequestActionMessage };
    }

    case "older": {
      const err = hasOnlyKeys(p, new Set(["earliestSeq"]));
      if (err) return fail(`older payload: ${err}`);
      if (!isSafeNonNegativeInt(p.earliestSeq)) {
        return fail("older payload: earliestSeq must be a safe non-negative integer");
      }
      return { ok: true, value: raw as unknown as OlderMessage };
    }

    case "draft": {
      const err = hasOnlyKeys(p, new Set(["draftVersion", "text"]));
      if (err) return fail(`draft payload: ${err}`);
      if (!isSafeNonNegativeInt(p.draftVersion)) {
        return fail("draft payload: draftVersion must be a safe non-negative integer");
      }
      if (typeof p.text !== "string" || p.text.length > MAX_DRAFT_CHARS) {
        return fail("draft payload: text must be a string within MAX_DRAFT_CHARS");
      }
      return { ok: true, value: raw as unknown as DraftMessage };
    }

    case "sendText": {
      // Strictly reject text, conversationId, target, or any extra field.
      const err = hasOnlyKeys(p, new Set(["draftVersion", "replyTo"]));
      if (err) return fail(`sendText payload: ${err}`);
      if (!isSafeNonNegativeInt(p.draftVersion)) {
        return fail("sendText payload: draftVersion must be a safe non-negative integer");
      }
      if ("replyTo" in p && p.replyTo !== undefined) {
        if (!isPlainObject(p.replyTo)) {
          return fail("sendText payload: replyTo must be a plain object");
        }
        const rtErr = hasOnlyKeys(p.replyTo, new Set(["serverMsgId", "preview"]));
        if (rtErr) return fail(`sendText.replyTo: ${rtErr}`);
        if (!isBoundedNonEmptyString(p.replyTo.serverMsgId)) {
          return fail("sendText.replyTo: invalid serverMsgId");
        }
        if (typeof p.replyTo.preview !== "string" || p.replyTo.preview.length > 512) {
          return fail("sendText.replyTo: invalid preview");
        }
      }
      return { ok: true, value: raw as unknown as SendTextMessage };
    }

    case "copyText": {
      const err = hasOnlyKeys(p, new Set(["text"]));
      if (err) return fail(`copyText payload: ${err}`);
      if (typeof p.text !== "string" || p.text.length > MAX_DRAFT_CHARS) {
        return fail("copyText payload: invalid text");
      }
      return { ok: true, value: raw as unknown as CopyTextMessage };
    }

    case "revokeMessage": {
      const err = hasOnlyKeys(p, new Set(["conversationId", "serverMsgId"]));
      if (err) return fail(`revokeMessage payload: ${err}`);
      if (!isBoundedNonEmptyString(p.conversationId)) {
        return fail("revokeMessage payload: invalid conversationId");
      }
      if (!isBoundedNonEmptyString(p.serverMsgId)) {
        return fail("revokeMessage payload: invalid serverMsgId");
      }
      return { ok: true, value: raw as unknown as RevokeMessage };
    }

    case "loadSettingsState": {
      const err = hasOnlyKeys(p, new Set());
      if (err) return fail(`loadSettingsState payload: ${err}`);
      return { ok: true, value: raw as unknown as LoadSettingsStateMessage };
    }

    case "updateProfile": {
      const err = hasOnlyKeys(p, new Set(["nickname"]));
      if (err) return fail(`updateProfile payload: ${err}`);
      if (!isOptionalBoundedString(p, "nickname", 128)) {
        return fail("updateProfile payload: invalid nickname");
      }
      return { ok: true, value: raw as unknown as UpdateProfileMessage };
    }

    case "updateSettings": {
      const err = hasOnlyKeys(p, new Set(["sendKey", "density", "receiveOpt"]));
      if (err) return fail(`updateSettings payload: ${err}`);
      if (
        "sendKey" in p &&
        p.sendKey !== undefined &&
        (typeof p.sendKey !== "string" || !SEND_KEY_MODES.has(p.sendKey))
      ) {
        return fail("updateSettings payload: invalid sendKey");
      }
      if (
        "density" in p &&
        p.density !== undefined &&
        (typeof p.density !== "string" || !DENSITY_MODES.has(p.density))
      ) {
        return fail("updateSettings payload: invalid density");
      }
      if (
        "receiveOpt" in p &&
        p.receiveOpt !== undefined &&
        (typeof p.receiveOpt !== "number" || !RECEIVE_OPTS.has(p.receiveOpt))
      ) {
        return fail("updateSettings payload: invalid receiveOpt");
      }
      return { ok: true, value: raw as unknown as UpdateSettingsMessage };
    }

    case "deviceAction": {
      const err = hasOnlyKeys(p, new Set(["action", "deviceId"]));
      if (err) return fail(`deviceAction payload: ${err}`);
      if (typeof p.action !== "string" || !DEVICE_ACTIONS.has(p.action)) {
        return fail("deviceAction payload: invalid action");
      }
      if (p.action === "kickoff" ? !isBoundedNonEmptyString(p.deviceId) : p.deviceId !== undefined) {
        return fail("deviceAction payload: invalid deviceId");
      }
      return { ok: true, value: raw as unknown as DeviceActionMessage };
    }

    case "openExternalLink": {
      const err = hasOnlyKeys(p, new Set(["url"]));
      if (err) return fail(`openExternalLink payload: ${err}`);
      if (!isBoundedNonEmptyString(p.url, 2048)) {
        return fail("openExternalLink payload: invalid url");
      }
      return { ok: true, value: raw as unknown as OpenExternalLinkMessage };
    }

    case "openFileLink": {
      const err = hasOnlyKeys(p, new Set(["path", "line", "endLine"]));
      if (err) return fail(`openFileLink payload: ${err}`);
      if (!isBoundedNonEmptyString(p.path, 1024)) {
        return fail("openFileLink payload: invalid path");
      }
      if ("line" in p && p.line !== undefined) {
        if (typeof p.line !== "number" || !Number.isSafeInteger(p.line) || p.line < 1) {
          return fail("openFileLink payload: invalid line");
        }
      }
      if ("endLine" in p && p.endLine !== undefined) {
        if (typeof p.endLine !== "number" || !Number.isSafeInteger(p.endLine) || p.endLine < 1) {
          return fail("openFileLink payload: invalid endLine");
        }
      }
      return { ok: true, value: raw as unknown as OpenFileLinkMessage };
    }

    case "reviewAgentChanges": {
      const err = hasOnlyKeys(p, new Set(["paths"]));
      if (err) return fail(`reviewAgentChanges payload: ${err}`);
      if (
        !Array.isArray(p.paths) ||
        p.paths.length < 1 ||
        p.paths.length > 32 ||
        !p.paths.every((item) => isBoundedNonEmptyString(item, 1024))
      ) {
        return fail("reviewAgentChanges payload: invalid paths");
      }
      return { ok: true, value: raw as unknown as ReviewAgentChangesMessage };
    }

    case "updateAgentThread": {
      const err = hasOnlyKeys(p, new Set(["conversationId", "activeAgentId", "permissionMode", "useWorktree"]));
      if (err) return fail(`updateAgentThread payload: ${err}`);
      if (!isBoundedNonEmptyString(p.conversationId)) {
        return fail("updateAgentThread payload: invalid conversationId");
      }
      if (!isOptionalNonEmptyBoundedString(p, "activeAgentId")) {
        return fail("updateAgentThread payload: invalid activeAgentId");
      }
      if ("permissionMode" in p && p.permissionMode !== undefined && p.permissionMode !== "plan" && p.permissionMode !== "ask" && p.permissionMode !== "auto") {
        return fail("updateAgentThread payload: invalid permissionMode");
      }
      if (!isOptionalBoolean(p, "useWorktree")) {
        return fail("updateAgentThread payload: invalid useWorktree");
      }
      return { ok: true, value: raw as unknown as UpdateAgentThreadMessage };
    }

    case "resetAgentThread": {
      const err = hasOnlyKeys(p, new Set(["conversationId"]));
      if (err) return fail(`resetAgentThread payload: ${err}`);
      if (!isBoundedNonEmptyString(p.conversationId)) {
        return fail("resetAgentThread payload: invalid conversationId");
      }
      return { ok: true, value: raw as unknown as ResetAgentThreadMessage };
    }

    case "resolveAgentPermission": {
      const err = hasOnlyKeys(p, new Set(["nonce", "decision"]));
      if (err) return fail(`resolveAgentPermission payload: ${err}`);
      if (!isBoundedNonEmptyString(p.nonce)) {
        return fail("resolveAgentPermission payload: invalid nonce");
      }
      if (p.decision !== "once" && p.decision !== "session" && p.decision !== "deny") {
        return fail("resolveAgentPermission payload: invalid decision");
      }
      return { ok: true, value: raw as unknown as ResolveAgentPermissionMessage };
    }

    case "threadWorktreeAction": {
      const err = hasOnlyKeys(p, new Set(["conversationId", "action", "message", "force"]));
      if (err) return fail(`threadWorktreeAction payload: ${err}`);
      if (!isBoundedNonEmptyString(p.conversationId)) {
        return fail("threadWorktreeAction payload: invalid conversationId");
      }
      if (p.action !== "commit" && p.action !== "merge" && p.action !== "cleanup" && p.action !== "diff") {
        return fail("threadWorktreeAction payload: invalid action");
      }
      if (!isOptionalBoundedString(p, "message", 512)) {
        return fail("threadWorktreeAction payload: invalid message");
      }
      if (!isOptionalBoolean(p, "force")) {
        return fail("threadWorktreeAction payload: invalid force");
      }
      return { ok: true, value: raw as unknown as ThreadWorktreeActionMessage };
    }

    case "manageTrustedBot": {
      const err = hasOnlyKeys(p, new Set(["action", "botUserId"]));
      if (err) return fail(`manageTrustedBot payload: ${err}`);
      if (p.action !== "add" && p.action !== "remove") {
        return fail("manageTrustedBot payload: invalid action");
      }
      if (!isBoundedNonEmptyString(p.botUserId, MAX_ID_LENGTH)) {
        return fail("manageTrustedBot payload: invalid botUserId");
      }
      return { ok: true, value: raw as unknown as ManageTrustedBotMessage };
    }

    case "agentCommand": {
      const err = hasOnlyKeys(p, new Set(["command", "replyToMsgId"]));
      if (err) return fail(`agentCommand payload: ${err}`);
      if (
        typeof p.command !== "string" ||
        !/^\/agent [a-zA-Z0-9 _./:-]{1,192}$/.test(p.command.trim())
      ) {
        return fail("agentCommand payload: invalid command");
      }
      if (!isOptionalNonEmptyBoundedString(p, "replyToMsgId")) {
        return fail("agentCommand payload: invalid replyToMsgId");
      }
      return { ok: true, value: raw as unknown as AgentCommandMessage };
    }

    case "retry": {
      const err = hasOnlyKeys(p, new Set(["clientMsgId"]));
      if (err) return fail(`retry payload: ${err}`);
      if (!isBoundedNonEmptyString(p.clientMsgId)) {
        return fail("retry payload: invalid clientMsgId");
      }
      return { ok: true, value: raw as unknown as RetryMessage };
    }

    case "focus": {
      const err = hasOnlyKeys(p, new Set(["focused"]));
      if (err) return fail(`focus payload: ${err}`);
      if (typeof p.focused !== "boolean") {
        return fail("focus payload: focused must be a boolean");
      }
      return { ok: true, value: raw as unknown as FocusMessage };
    }

    case "atBottom": {
      const err = hasOnlyKeys(
        p,
        new Set(["atBottom", "renderedMaxSeq", "revision"]),
      );
      if (err) return fail(`atBottom payload: ${err}`);
      if (typeof p.atBottom !== "boolean") {
        return fail("atBottom payload: atBottom must be a boolean");
      }
      if (!isSafeNonNegativeInt(p.renderedMaxSeq)) {
        return fail("atBottom payload: renderedMaxSeq must be a safe non-negative integer");
      }
      if (!isSafeNonNegativeInt(p.revision)) {
        return fail("atBottom payload: revision must be a safe non-negative integer");
      }
      return { ok: true, value: raw as unknown as AtBottomMessage };
    }

    case "cancelPreview": {
      const err = hasOnlyKeys(p, new Set(["previewId"]));
      if (err) return fail(`cancelPreview payload: ${err}`);
      if (!isBoundedNonEmptyString(p.previewId)) {
        return fail("cancelPreview payload: invalid previewId");
      }
      return { ok: true, value: raw as unknown as CancelPreviewMessage };
    }

    case "locate": {
      // Strictly reject path, url, command, rev, text, or any extra field.
      const err = hasOnlyKeys(p, new Set(["serverMsgId", "localId"]));
      if (err) return fail(`locate payload: ${err}`);
      if (!isBoundedNonEmptyString(p.localId)) {
        return fail("locate payload: invalid localId");
      }
      if (!isOptionalNonEmptyBoundedString(p, "serverMsgId")) {
        return fail("locate payload: invalid serverMsgId");
      }
      return { ok: true, value: raw as unknown as LocateMessage };
    }

    case "loadAttachmentMedia": {
      // Strictly forbid client-supplied URL or attachmentId; host resolves from authoritative message.
      const err = hasOnlyKeys(p, new Set(["localId", "serverMsgId", "variant"]));
      if (err) return fail(`loadAttachmentMedia payload: ${err}`);
      if (!isBoundedNonEmptyString(p.localId)) {
        return fail("loadAttachmentMedia payload: invalid localId");
      }
      if (!isOptionalNonEmptyBoundedString(p, "serverMsgId")) {
        return fail("loadAttachmentMedia payload: invalid serverMsgId");
      }
      if (
        "variant" in p &&
        p.variant !== undefined &&
        (typeof p.variant !== "string" || !ATTACHMENT_VARIANTS.has(p.variant))
      ) {
        return fail("loadAttachmentMedia payload: invalid variant");
      }
      return { ok: true, value: raw as unknown as LoadAttachmentMediaMessage };
    }

    case "downloadAttachment": {
      const err = hasOnlyKeys(p, new Set(["localId", "serverMsgId"]));
      if (err) return fail(`downloadAttachment payload: ${err}`);
      if (!isBoundedNonEmptyString(p.localId)) {
        return fail("downloadAttachment payload: invalid localId");
      }
      if (!isOptionalNonEmptyBoundedString(p, "serverMsgId")) {
        return fail("downloadAttachment payload: invalid serverMsgId");
      }
      return { ok: true, value: raw as unknown as DownloadAttachmentMessage };
    }

    case "uiAction": {
      const err = hasOnlyKeys(p, new Set(["action"]));
      if (err) return fail(`uiAction payload: ${err}`);
      if (typeof p.action !== "string" || !UI_ACTIONS.has(p.action)) {
        return fail("uiAction payload: invalid action");
      }
      return { ok: true, value: raw as unknown as UiActionMessage };
    }

    case "logPreviewEdit": {
      const err = hasOnlyKeys(p, new Set(["previewId", "editedText"]));
      if (err) return fail(`logPreviewEdit payload: ${err}`);
      if (!isBoundedNonEmptyString(p.previewId)) {
        return fail("logPreviewEdit payload: invalid previewId");
      }
      if (
        typeof p.editedText !== "string" ||
        p.editedText.length > MAX_DRAFT_CHARS
      ) {
        return fail("logPreviewEdit payload: invalid editedText");
      }
      return { ok: true, value: raw as unknown as LogPreviewEditMessage };
    }

    case "loadConversationDetail": {
      const err = hasOnlyKeys(p, new Set());
      if (err) return fail(`loadConversationDetail payload: ${err}`);
      return { ok: true, value: raw as unknown as LoadConversationDetailMessage };
    }

    case "updateConversationPref": {
      const err = hasOnlyKeys(p, new Set(["pinned", "recvMsgOpt"]));
      if (err) return fail(`updateConversationPref payload: ${err}`);
      if (!isOptionalBoolean(p, "pinned")) {
        return fail("updateConversationPref payload: invalid pinned");
      }
      if (
        "recvMsgOpt" in p &&
        p.recvMsgOpt !== undefined &&
        (typeof p.recvMsgOpt !== "number" || !RECEIVE_OPTS.has(p.recvMsgOpt))
      ) {
        return fail("updateConversationPref payload: invalid recvMsgOpt");
      }
      return { ok: true, value: raw as unknown as UpdateConversationPrefMessage };
    }

    case "conversationAction": {
      const err = hasOnlyKeys(p, new Set(["action"]));
      if (err) return fail(`conversationAction payload: ${err}`);
      if (typeof p.action !== "string" || !CONVERSATION_ACTIONS.has(p.action)) {
        return fail("conversationAction payload: invalid action");
      }
      return { ok: true, value: raw as unknown as ConversationActionMessage };
    }

    case "groupMemberAction": {
      const err = hasOnlyKeys(p, new Set(["action", "userId"]));
      if (err) return fail(`groupMemberAction payload: ${err}`);
      if (typeof p.action !== "string" || !GROUP_MEMBER_ACTIONS.has(p.action)) {
        return fail("groupMemberAction payload: invalid action");
      }
      if (!isBoundedNonEmptyString(p.userId)) {
        return fail("groupMemberAction payload: invalid userId");
      }
      return { ok: true, value: raw as unknown as GroupMemberActionMessage };
    }

    default:
      return fail(`unsupported message type: "${raw.type}"`);
  }
}

const SESSION_STATUS_KEYS = new Set([
  "phase",
  "userId",
  "displayName",
  "apiBaseUrl",
  "wsUrl",
  "endpointsConfigured",
  "workspaceTrusted",
  "gitAvailable",
  "activeProjectLabel",
  "activeRepoKey",
  "boundGroupIds",
  "defaultGroupId",
  "unreadTotal",
  "errorMessage",
  "canRetry",
  "sendKey",
  "density",
  "avatarDataUrl",
  "trustedHostingDomains",
  "trustedBotUserIds",
]);

const CONVERSATION_KEYS = new Set([
  "conversationId",
  "kind",
  "title",
  "targetId",
  "lastMessagePreview",
  "lastMessageTime",
  "unreadCount",
  "pinned",
  "receiveOpt",
  "isProjectGroup",
  "isDefaultProjectGroup",
]);

const CONVERSATION_DETAIL_KEYS = new Set([
  "conversationId",
  "kind",
  "targetId",
  "title",
  "pinned",
  "receiveOpt",
  "maxSeq",
  "readSeq",
  "peerDeliveredSeq",
  "peerReadSeq",
  "dismissed",
  "blocked",
  "isProjectGroup",
  "isDefaultProjectGroup",
  "groupDetail",
  "members",
  "loading",
  "error",
]);

const GROUP_DETAIL_KEYS = new Set([
  "groupId",
  "groupName",
  "notification",
  "introduction",
  "memberCount",
  "myRoleLevel",
  "ownerUserId",
]);

const GROUP_MEMBER_KEYS = new Set([
  "userId",
  "displayName",
  "roleLevel",
  "muted",
  "avatarDataUrl",
]);

const MESSAGE_ITEM_KEYS = new Set([
  "localId",
  "serverMsgId",
  "clientMsgId",
  "conversationId",
  "senderId",
  "senderName",
  "seq",
  "sendTime",
  "text",
  "deliveryState",
  "isSelf",
  "revoked",
  "revokeOperatorName",
  "failReason",
  "canRetry",
  "attachment",
  "replyToMsgId",
  "replyToPreview",
]);

const SETTINGS_STATE_KEYS = new Set([
  "userId",
  "displayName",
  "avatarDataUrl",
  "deviceId",
  "sendKey",
  "density",
  "receiveOpt",
  "devices",
  "diagnostics",
  "loading",
  "saving",
  "error",
  "notice",
]);

const SETTINGS_DEVICE_KEYS = new Set([
  "deviceId",
  "platformName",
  "connectedAt",
  "lastActiveTime",
  "current",
]);

const SETTINGS_DIAG_KEYS = new Set(["label", "value", "fullWidth"]);

const ATTACHMENT_KEYS = new Set([
  "kind",
  "attachmentId",
  "fileName",
  "mimeType",
  "fileSize",
  "width",
  "height",
  "durationMs",
]);

const ATTACHMENT_MEDIA_KEYS = new Set([
  "localId",
  "attachmentId",
  "mimeType",
  "dataUrl",
  "error",
]);

const SHARE_PREVIEW_KEYS = new Set([
  "previewId",
  "kind",
  "targetConversationId",
  "targetKind",
  "targetName",
  "targetId",
  "finalText",
  "byteLength",
  "maxBytes",
  "badge",
  "redactionSummary",
  "hasAmbiguityWarning",
]);

const REDACTION_ITEM_KEYS = new Set(["category", "count"]);

const HOST_ERROR_KEYS = new Set(["requestId", "code", "message", "actions"]);

const FRIEND_ITEM_KEYS = new Set(["userId", "displayName", "pinned"]);
const FRIEND_REQUEST_ITEM_KEYS = new Set([
  "fromUserId",
  "toUserId",
  "requestMessage",
  "status",
  "createTime",
]);
const GROUP_ITEM_KEYS = new Set(["groupId", "groupName"]);

function validateFriendProjection(item: unknown): string | null {
  if (!isPlainObject(item)) return "friend item must be a plain object";
  const extra = hasOnlyKeys(item, FRIEND_ITEM_KEYS);
  if (extra) return `friend item: ${extra}`;
  if (!isBoundedNonEmptyString(item.userId)) return "friend item: invalid userId";
  if (typeof item.displayName !== "string") return "friend item: invalid displayName";
  if (typeof item.pinned !== "boolean") return "friend item: invalid pinned";
  return null;
}

function validateFriendRequestProjection(item: unknown): string | null {
  if (!isPlainObject(item)) return "friendRequest item must be a plain object";
  const extra = hasOnlyKeys(item, FRIEND_REQUEST_ITEM_KEYS);
  if (extra) return `friendRequest item: ${extra}`;
  if (!isBoundedNonEmptyString(item.fromUserId)) {
    return "friendRequest item: invalid fromUserId";
  }
  if (!isBoundedNonEmptyString(item.toUserId)) {
    return "friendRequest item: invalid toUserId";
  }
  if (typeof item.requestMessage !== "string" || item.requestMessage.length > 4096) {
    return "friendRequest item: invalid requestMessage";
  }
  if (typeof item.status !== "number" || !Number.isSafeInteger(item.status)) {
    return "friendRequest item: invalid status";
  }
  if (!isSafeNonNegativeInt(item.createTime)) {
    return "friendRequest item: invalid createTime";
  }
  return null;
}

function validateGroupProjection(item: unknown): string | null {
  if (!isPlainObject(item)) return "group item must be a plain object";
  const extra = hasOnlyKeys(item, GROUP_ITEM_KEYS);
  if (extra) return `group item: ${extra}`;
  if (!isBoundedNonEmptyString(item.groupId)) return "group item: invalid groupId";
  if (typeof item.groupName !== "string") return "group item: invalid groupName";
  return null;
}

function validateConversationProjection(item: unknown): string | null {
  if (!isPlainObject(item)) return "conversation item must be a plain object";
  const extra = hasOnlyKeys(item, CONVERSATION_KEYS);
  if (extra) return `conversation item: ${extra}`;
  if (!isBoundedNonEmptyString(item.conversationId)) {
    return "conversation item: invalid conversationId";
  }
  if (typeof item.kind !== "string" || !CONVERSATION_KINDS.has(item.kind)) {
    return "conversation item: invalid kind";
  }
  if (typeof item.title !== "string") return "conversation item: invalid title";
  if (typeof item.targetId !== "string") {
    return "conversation item: invalid targetId";
  }
  if (typeof item.lastMessagePreview !== "string") {
    return "conversation item: invalid lastMessagePreview";
  }
  if (!isSafeNonNegativeInt(item.lastMessageTime)) {
    return "conversation item: invalid lastMessageTime";
  }
  if (!isSafeNonNegativeInt(item.unreadCount)) {
    return "conversation item: invalid unreadCount";
  }
  if (typeof item.pinned !== "boolean") {
    return "conversation item: invalid pinned";
  }
  if (
    "receiveOpt" in item &&
    item.receiveOpt !== undefined &&
    (typeof item.receiveOpt !== "number" || !RECEIVE_OPTS.has(item.receiveOpt))
  ) {
    return "conversation item: invalid receiveOpt";
  }
  if (typeof item.isProjectGroup !== "boolean") {
    return "conversation item: invalid isProjectGroup";
  }
  if (typeof item.isDefaultProjectGroup !== "boolean") {
    return "conversation item: invalid isDefaultProjectGroup";
  }
  return null;
}

function validateGroupDetailProjection(item: unknown): string | null {
  if (!isPlainObject(item)) return "groupDetail must be a plain object";
  const extra = hasOnlyKeys(item, GROUP_DETAIL_KEYS);
  if (extra) return `groupDetail: ${extra}`;
  if (!isBoundedNonEmptyString(item.groupId)) return "groupDetail: invalid groupId";
  if (typeof item.groupName !== "string" || item.groupName.length > 1024) {
    return "groupDetail: invalid groupName";
  }
  if (!isOptionalBoundedString(item, "notification", 4096)) {
    return "groupDetail: invalid notification";
  }
  if (!isOptionalBoundedString(item, "introduction", 4096)) {
    return "groupDetail: invalid introduction";
  }
  if (!isSafeNonNegativeInt(item.memberCount)) return "groupDetail: invalid memberCount";
  if (typeof item.myRoleLevel !== "number" || !Number.isSafeInteger(item.myRoleLevel)) {
    return "groupDetail: invalid myRoleLevel";
  }
  if (!isOptionalBoundedString(item, "ownerUserId")) {
    return "groupDetail: invalid ownerUserId";
  }
  return null;
}

function validateGroupMemberProjection(item: unknown): string | null {
  if (!isPlainObject(item)) return "groupMember must be a plain object";
  const extra = hasOnlyKeys(item, GROUP_MEMBER_KEYS);
  if (extra) return `groupMember: ${extra}`;
  if (!isBoundedNonEmptyString(item.userId)) return "groupMember: invalid userId";
  if (typeof item.displayName !== "string" || item.displayName.length > 1024) {
    return "groupMember: invalid displayName";
  }
  if (typeof item.roleLevel !== "number" || !Number.isSafeInteger(item.roleLevel)) {
    return "groupMember: invalid roleLevel";
  }
  if (typeof item.muted !== "boolean") return "groupMember: invalid muted";
  if (
    "avatarDataUrl" in item &&
    item.avatarDataUrl !== undefined &&
    (typeof item.avatarDataUrl !== "string" ||
      !/^data:image\/[a-z0-9.+-]+;base64,/i.test(item.avatarDataUrl))
  ) {
    return "groupMember: invalid avatarDataUrl";
  }
  return null;
}

function validateMessageProjection(item: unknown): string | null {
  if (!isPlainObject(item)) return "message item must be a plain object";
  const extra = hasOnlyKeys(item, MESSAGE_ITEM_KEYS);
  if (extra) return `message item: ${extra}`;
  if (!isBoundedNonEmptyString(item.localId)) {
    return "message item: invalid localId";
  }
  if (!isOptionalNonEmptyBoundedString(item, "serverMsgId")) {
    return "message item: invalid serverMsgId";
  }
  if (!isOptionalNonEmptyBoundedString(item, "clientMsgId")) {
    return "message item: invalid clientMsgId";
  }
  if (!isBoundedNonEmptyString(item.conversationId)) {
    return "message item: invalid conversationId";
  }
  if (typeof item.senderId !== "string") {
    return "message item: invalid senderId";
  }
  if (typeof item.senderName !== "string") {
    return "message item: invalid senderName";
  }
  if (!isSafeNonNegativeInt(item.seq)) {
    return "message item: invalid seq";
  }
  if (!isSafeNonNegativeInt(item.sendTime)) {
    return "message item: invalid sendTime";
  }
  if (typeof item.text !== "string") {
    return "message item: invalid text";
  }
  if (
    typeof item.deliveryState !== "string" ||
    !DELIVERY_STATES.has(item.deliveryState)
  ) {
    return "message item: invalid deliveryState";
  }
  if (typeof item.isSelf !== "boolean") {
    return "message item: invalid isSelf";
  }
  if (typeof item.revoked !== "boolean") {
    return "message item: invalid revoked";
  }
  if (!isOptionalBoundedString(item, "revokeOperatorName", 1024)) {
    return "message item: invalid revokeOperatorName";
  }
  if (!isOptionalBoundedString(item, "failReason", 4096)) {
    return "message item: invalid failReason";
  }
  if (typeof item.canRetry !== "boolean") {
    return "message item: invalid canRetry";
  }
  if ("attachment" in item && item.attachment !== undefined) {
    const attErr = validateAttachmentProjection(item.attachment);
    if (attErr) return attErr;
  }
  if (!isOptionalBoundedString(item, "replyToMsgId", MAX_ID_LENGTH)) {
    return "message item: invalid replyToMsgId";
  }
  if (!isOptionalBoundedString(item, "replyToPreview", 512)) {
    return "message item: invalid replyToPreview";
  }
  return null;
}

function validateAttachmentProjection(att: unknown): string | null {
  if (!isPlainObject(att)) return "attachment must be a plain object";
  const extra = hasOnlyKeys(att, ATTACHMENT_KEYS);
  if (extra) return `attachment: ${extra}`;
  if (typeof att.kind !== "string" || !ATTACHMENT_KINDS.has(att.kind)) {
    return "attachment: invalid kind";
  }
  if (!isBoundedNonEmptyString(att.attachmentId)) {
    return "attachment: invalid attachmentId";
  }
  if (!isOptionalBoundedString(att, "fileName", 512)) {
    return "attachment: invalid fileName";
  }
  if (!isOptionalBoundedString(att, "mimeType", 256)) {
    return "attachment: invalid mimeType";
  }
  for (const numKey of ["fileSize", "width", "height", "durationMs"] as const) {
    if (numKey in att && att[numKey] !== undefined && !isSafeNonNegativeInt(att[numKey])) {
      return `attachment: invalid ${numKey}`;
    }
  }
  return null;
}

function validateSharePreview(preview: unknown): string | null {
  if (!isPlainObject(preview)) return "sharePreview must be a plain object";
  const extra = hasOnlyKeys(preview, SHARE_PREVIEW_KEYS);
  if (extra) return `sharePreview: ${extra}`;
  if (!isBoundedNonEmptyString(preview.previewId)) {
    return "sharePreview: invalid previewId";
  }
  if (typeof preview.kind !== "string" || !SHARE_KINDS.has(preview.kind)) {
    return "sharePreview: invalid kind";
  }
  if (!isBoundedNonEmptyString(preview.targetConversationId)) {
    return "sharePreview: invalid targetConversationId";
  }
  if (
    typeof preview.targetKind !== "string" ||
    !CONVERSATION_KINDS.has(preview.targetKind)
  ) {
    return "sharePreview: invalid targetKind";
  }
  if (typeof preview.targetName !== "string") {
    return "sharePreview: invalid targetName";
  }
  if (typeof preview.targetId !== "string") {
    return "sharePreview: invalid targetId";
  }
  if (typeof preview.finalText !== "string") {
    return "sharePreview: invalid finalText";
  }
  if (!isSafeNonNegativeInt(preview.byteLength)) {
    return "sharePreview: invalid byteLength";
  }
  if (!isSafeNonNegativeInt(preview.maxBytes)) {
    return "sharePreview: invalid maxBytes";
  }
  if (typeof preview.badge !== "string") {
    return "sharePreview: invalid badge";
  }
  if ("redactionSummary" in preview && preview.redactionSummary !== undefined) {
    if (!Array.isArray(preview.redactionSummary)) {
      return "sharePreview: redactionSummary must be an array";
    }
    for (const entry of preview.redactionSummary) {
      if (!isPlainObject(entry)) {
        return "sharePreview: redactionSummary item must be a plain object";
      }
      const entryExtra = hasOnlyKeys(entry, REDACTION_ITEM_KEYS);
      if (entryExtra) return `sharePreview.redactionSummary: ${entryExtra}`;
      if (typeof entry.category !== "string") {
        return "sharePreview.redactionSummary: invalid category";
      }
      if (!isSafeNonNegativeInt(entry.count)) {
        return "sharePreview.redactionSummary: invalid count";
      }
    }
  }
  if (!isOptionalBoolean(preview, "hasAmbiguityWarning")) {
    return "sharePreview: invalid hasAmbiguityWarning";
  }
  return null;
}

export function parseHostToWebviewMessage(
  raw: unknown,
): ParseResult<HostToWebviewMessage> {
  if (!isPlainObject(raw)) {
    return fail("message must be a plain object");
  }
  const extraKey = hasOnlyKeys(raw, HOST_ENVELOPE_KEYS);
  if (extraKey) {
    return fail(`invalid envelope: ${extraKey}`);
  }
  if (raw.v !== PROTOCOL_VERSION) {
    return fail(`unsupported protocol version: ${String(raw.v)}`);
  }
  if (typeof raw.type !== "string") {
    return fail("message type must be a string");
  }
  if (!isSafeNonNegativeInt(raw.epoch)) {
    return fail("epoch must be a safe non-negative integer");
  }
  if (!isSafeNonNegativeInt(raw.binding)) {
    return fail("binding must be a safe non-negative integer");
  }
  if (!isSafeNonNegativeInt(raw.revision)) {
    return fail("revision must be a safe non-negative integer");
  }
  if (!isPlainObject(raw.payload)) {
    return fail("payload must be a plain object");
  }

  const sizeErr = checkSerializedByteSize(raw, MAX_HOST_PAYLOAD_BYTES);
  if (sizeErr) {
    return fail(sizeErr);
  }

  const p = raw.payload;

  switch (raw.type) {
    case "sessionStatus": {
      const err = hasOnlyKeys(p, SESSION_STATUS_KEYS);
      if (err) return fail(`sessionStatus payload: ${err}`);
      if (typeof p.phase !== "string" || !CONNECTION_PHASES.has(p.phase)) {
        return fail("sessionStatus payload: invalid phase");
      }
      if (!isOptionalBoundedString(p, "userId")) {
        return fail("sessionStatus payload: invalid userId");
      }
      if (!isOptionalBoundedString(p, "displayName", 1024)) {
        return fail("sessionStatus payload: invalid displayName");
      }
      if (!isOptionalBoundedString(p, "apiBaseUrl", 2048)) {
        return fail("sessionStatus payload: invalid apiBaseUrl");
      }
      if (!isOptionalBoundedString(p, "wsUrl", 2048)) {
        return fail("sessionStatus payload: invalid wsUrl");
      }
      if (typeof p.endpointsConfigured !== "boolean") {
        return fail("sessionStatus payload: invalid endpointsConfigured");
      }
      if (typeof p.workspaceTrusted !== "boolean") {
        return fail("sessionStatus payload: invalid workspaceTrusted");
      }
      if (typeof p.gitAvailable !== "boolean") {
        return fail("sessionStatus payload: invalid gitAvailable");
      }
      if (!isOptionalBoundedString(p, "activeProjectLabel", 1024)) {
        return fail("sessionStatus payload: invalid activeProjectLabel");
      }
      if (!isOptionalBoundedString(p, "activeRepoKey", 1024)) {
        return fail("sessionStatus payload: invalid activeRepoKey");
      }
      if (
        !Array.isArray(p.boundGroupIds) ||
        !p.boundGroupIds.every((id) => isBoundedNonEmptyString(id))
      ) {
        return fail("sessionStatus payload: invalid boundGroupIds");
      }
      if (
        "defaultGroupId" in p &&
        p.defaultGroupId !== undefined &&
        p.defaultGroupId !== null &&
        !isBoundedNonEmptyString(p.defaultGroupId)
      ) {
        return fail("sessionStatus payload: invalid defaultGroupId");
      }
      if (!isSafeNonNegativeInt(p.unreadTotal)) {
        return fail("sessionStatus payload: invalid unreadTotal");
      }
      if (!isOptionalBoundedString(p, "errorMessage", 4096)) {
        return fail("sessionStatus payload: invalid errorMessage");
      }
      if (!isOptionalBoolean(p, "canRetry")) {
        return fail("sessionStatus payload: invalid canRetry");
      }
      if (
        "sendKey" in p &&
        p.sendKey !== undefined &&
        (typeof p.sendKey !== "string" || !SEND_KEY_MODES.has(p.sendKey))
      ) {
        return fail("sessionStatus payload: invalid sendKey");
      }
      if (
        "density" in p &&
        p.density !== undefined &&
        (typeof p.density !== "string" || !DENSITY_MODES.has(p.density))
      ) {
        return fail("sessionStatus payload: invalid density");
      }
      if (
        "avatarDataUrl" in p &&
        p.avatarDataUrl != null &&
        (typeof p.avatarDataUrl !== "string" ||
          !/^data:image\/[a-z0-9.+-]+;base64,/i.test(p.avatarDataUrl))
      ) {
        return fail("sessionStatus payload: invalid avatarDataUrl");
      }
      if ("trustedHostingDomains" in p && p.trustedHostingDomains !== undefined) {
        if (
          !Array.isArray(p.trustedHostingDomains) ||
          p.trustedHostingDomains.length > 64 ||
          !p.trustedHostingDomains.every((d) => isBoundedNonEmptyString(d, 256))
        ) {
          return fail("sessionStatus payload: invalid trustedHostingDomains");
        }
      }
      if ("trustedBotUserIds" in p && p.trustedBotUserIds !== undefined) {
        if (
          !Array.isArray(p.trustedBotUserIds) ||
          p.trustedBotUserIds.length > 64 ||
          !p.trustedBotUserIds.every((id) => isBoundedNonEmptyString(id, MAX_ID_LENGTH))
        ) {
          return fail("sessionStatus payload: invalid trustedBotUserIds");
        }
      }
      return { ok: true, value: raw as unknown as SessionStatusMessage };
    }

    case "conversations": {
      const err = hasOnlyKeys(
        p,
        new Set(["items", "loading", "error", "activeConversationId"]),
      );
      if (err) return fail(`conversations payload: ${err}`);
      if (!Array.isArray(p.items)) {
        return fail("conversations payload: items must be an array");
      }
      for (const item of p.items) {
        const itemErr = validateConversationProjection(item);
        if (itemErr) return fail(itemErr);
      }
      if (typeof p.loading !== "boolean") {
        return fail("conversations payload: loading must be a boolean");
      }
      if (!isOptionalBoundedString(p, "error", 4096)) {
        return fail("conversations payload: invalid error");
      }
      if (!isOptionalNonEmptyBoundedString(p, "activeConversationId")) {
        return fail("conversations payload: invalid activeConversationId");
      }
      return { ok: true, value: raw as unknown as ConversationsMessage };
    }

    case "roster": {
      const err = hasOnlyKeys(
        p,
        new Set([
          "friends",
          "incomingRequests",
          "outgoingRequests",
          "groups",
          "loading",
        ]),
      );
      if (err) return fail(`roster payload: ${err}`);
      if (!Array.isArray(p.friends)) {
        return fail("roster payload: friends must be an array");
      }
      for (const item of p.friends) {
        const itemErr = validateFriendProjection(item);
        if (itemErr) return fail(itemErr);
      }
      if (!Array.isArray(p.incomingRequests)) {
        return fail("roster payload: incomingRequests must be an array");
      }
      for (const item of p.incomingRequests) {
        const itemErr = validateFriendRequestProjection(item);
        if (itemErr) return fail(itemErr);
      }
      if (!Array.isArray(p.outgoingRequests)) {
        return fail("roster payload: outgoingRequests must be an array");
      }
      for (const item of p.outgoingRequests) {
        const itemErr = validateFriendRequestProjection(item);
        if (itemErr) return fail(itemErr);
      }
      if (!Array.isArray(p.groups)) {
        return fail("roster payload: groups must be an array");
      }
      for (const item of p.groups) {
        const itemErr = validateGroupProjection(item);
        if (itemErr) return fail(itemErr);
      }
      if (typeof p.loading !== "boolean") {
        return fail("roster payload: loading must be a boolean");
      }
      return { ok: true, value: raw as unknown as RosterMessage };
    }

    case "messages": {
      const err = hasOnlyKeys(
        p,
        new Set([
          "conversationId",
          "title",
          "kind",
          "targetId",
          "items",
          "hasMore",
          "reachedLocalLimit",
          "loadingOlder",
          "olderError",
          "anchorLocalId",
        ]),
      );
      if (err) return fail(`messages payload: ${err}`);
      if (!isBoundedNonEmptyString(p.conversationId)) {
        return fail("messages payload: invalid conversationId");
      }
      if (typeof p.title !== "string") {
        return fail("messages payload: invalid title");
      }
      if (typeof p.kind !== "string" || !CONVERSATION_KINDS.has(p.kind)) {
        return fail("messages payload: invalid kind");
      }
      if (typeof p.targetId !== "string") {
        return fail("messages payload: invalid targetId");
      }
      if (!Array.isArray(p.items)) {
        return fail("messages payload: items must be an array");
      }
      for (const item of p.items) {
        const itemErr = validateMessageProjection(item);
        if (itemErr) return fail(itemErr);
      }
      if (typeof p.hasMore !== "boolean") {
        return fail("messages payload: hasMore must be a boolean");
      }
      if (typeof p.reachedLocalLimit !== "boolean") {
        return fail("messages payload: reachedLocalLimit must be a boolean");
      }
      if (typeof p.loadingOlder !== "boolean") {
        return fail("messages payload: loadingOlder must be a boolean");
      }
      if (!isOptionalBoundedString(p, "olderError", 4096)) {
        return fail("messages payload: invalid olderError");
      }
      if (!isOptionalNonEmptyBoundedString(p, "anchorLocalId")) {
        return fail("messages payload: invalid anchorLocalId");
      }
      return { ok: true, value: raw as unknown as MessagesMessage };
    }

    case "draftChanged": {
      const err = hasOnlyKeys(
        p,
        new Set(["conversationId", "draftVersion", "text", "editable", "conflict"]),
      );
      if (err) return fail(`draftChanged payload: ${err}`);
      if (!isBoundedNonEmptyString(p.conversationId)) {
        return fail("draftChanged payload: invalid conversationId");
      }
      if (!isSafeNonNegativeInt(p.draftVersion)) {
        return fail("draftChanged payload: invalid draftVersion");
      }
      if (typeof p.text !== "string" || p.text.length > MAX_DRAFT_CHARS) {
        return fail("draftChanged payload: invalid text");
      }
      if (typeof p.editable !== "boolean") {
        return fail("draftChanged payload: editable must be a boolean");
      }
      if (!isOptionalBoolean(p, "conflict")) {
        return fail("draftChanged payload: invalid conflict");
      }
      return { ok: true, value: raw as unknown as DraftChangedMessage };
    }

    case "sharePreview": {
      const err = hasOnlyKeys(p, new Set(["preview"]));
      if (err) return fail(`sharePreview payload: ${err}`);
      if (p.preview !== null) {
        const previewErr = validateSharePreview(p.preview);
        if (previewErr) return fail(previewErr);
      }
      return { ok: true, value: raw as unknown as SharePreviewMessage };
    }

    case "attachmentMedia": {
      const err = hasOnlyKeys(p, ATTACHMENT_MEDIA_KEYS);
      if (err) return fail(`attachmentMedia payload: ${err}`);
      if (!isBoundedNonEmptyString(p.localId)) {
        return fail("attachmentMedia payload: invalid localId");
      }
      if (!isBoundedNonEmptyString(p.attachmentId)) {
        return fail("attachmentMedia payload: invalid attachmentId");
      }
      if (typeof p.mimeType !== "string" || p.mimeType.length > 256) {
        return fail("attachmentMedia payload: invalid mimeType");
      }
      if ("dataUrl" in p && p.dataUrl !== undefined) {
        if (
          typeof p.dataUrl !== "string" ||
          !/^data:(?:image|audio|video)\/[a-z0-9.+-]+;base64,/i.test(p.dataUrl)
        ) {
          return fail("attachmentMedia payload: invalid dataUrl");
        }
      }
      if (!isOptionalBoundedString(p, "error", 2048)) {
        return fail("attachmentMedia payload: invalid error");
      }
      return { ok: true, value: raw as unknown as AttachmentMediaMessage };
    }

    case "conversationDetail": {
      const err = hasOnlyKeys(p, CONVERSATION_DETAIL_KEYS);
      if (err) return fail(`conversationDetail payload: ${err}`);
      if (!isBoundedNonEmptyString(p.conversationId)) {
        return fail("conversationDetail payload: invalid conversationId");
      }
      if (typeof p.kind !== "string" || !CONVERSATION_KINDS.has(p.kind)) {
        return fail("conversationDetail payload: invalid kind");
      }
      if (typeof p.targetId !== "string" || p.targetId.length > MAX_ID_LENGTH) {
        return fail("conversationDetail payload: invalid targetId");
      }
      if (typeof p.title !== "string" || p.title.length > 1024) {
        return fail("conversationDetail payload: invalid title");
      }
      if (typeof p.pinned !== "boolean") {
        return fail("conversationDetail payload: invalid pinned");
      }
      if (typeof p.receiveOpt !== "number" || !RECEIVE_OPTS.has(p.receiveOpt)) {
        return fail("conversationDetail payload: invalid receiveOpt");
      }
      for (const k of ["maxSeq", "readSeq", "peerDeliveredSeq", "peerReadSeq"] as const) {
        if (!isSafeNonNegativeInt(p[k])) {
          return fail(`conversationDetail payload: invalid ${k}`);
        }
      }
      if (!isOptionalBoolean(p, "dismissed")) {
        return fail("conversationDetail payload: invalid dismissed");
      }
      if (!isOptionalBoolean(p, "blocked")) {
        return fail("conversationDetail payload: invalid blocked");
      }
      if (typeof p.isProjectGroup !== "boolean") {
        return fail("conversationDetail payload: invalid isProjectGroup");
      }
      if (typeof p.isDefaultProjectGroup !== "boolean") {
        return fail("conversationDetail payload: invalid isDefaultProjectGroup");
      }
      if ("groupDetail" in p && p.groupDetail !== undefined) {
        const gdErr = validateGroupDetailProjection(p.groupDetail);
        if (gdErr) return fail(gdErr);
      }
      if ("members" in p && p.members !== undefined) {
        if (!Array.isArray(p.members)) {
          return fail("conversationDetail payload: members must be an array");
        }
        for (const m of p.members) {
          const mErr = validateGroupMemberProjection(m);
          if (mErr) return fail(mErr);
        }
      }
      if (typeof p.loading !== "boolean") {
        return fail("conversationDetail payload: invalid loading");
      }
      if (!isOptionalBoundedString(p, "error", 4096)) {
        return fail("conversationDetail payload: invalid error");
      }
      return { ok: true, value: raw as unknown as ConversationDetailMessage };
    }

    case "settingsState": {
      const err = hasOnlyKeys(p, SETTINGS_STATE_KEYS);
      if (err) return fail(`settingsState payload: ${err}`);
      if (!isOptionalBoundedString(p, "userId")) {
        return fail("settingsState payload: invalid userId");
      }
      if (!isOptionalBoundedString(p, "displayName", 1024)) {
        return fail("settingsState payload: invalid displayName");
      }
      if (
        "avatarDataUrl" in p &&
        p.avatarDataUrl !== undefined &&
        (typeof p.avatarDataUrl !== "string" ||
          !/^data:image\/[a-z0-9.+-]+;base64,/i.test(p.avatarDataUrl))
      ) {
        return fail("settingsState payload: invalid avatarDataUrl");
      }
      if (!isOptionalBoundedString(p, "deviceId")) {
        return fail("settingsState payload: invalid deviceId");
      }
      if (typeof p.sendKey !== "string" || !SEND_KEY_MODES.has(p.sendKey)) {
        return fail("settingsState payload: invalid sendKey");
      }
      if (typeof p.density !== "string" || !DENSITY_MODES.has(p.density)) {
        return fail("settingsState payload: invalid density");
      }
      if (typeof p.receiveOpt !== "number" || !RECEIVE_OPTS.has(p.receiveOpt)) {
        return fail("settingsState payload: invalid receiveOpt");
      }
      if (!Array.isArray(p.devices)) {
        return fail("settingsState payload: devices must be an array");
      }
      for (const dev of p.devices) {
        if (!isPlainObject(dev)) return fail("settingsState.devices: item must be object");
        const dErr = hasOnlyKeys(dev, SETTINGS_DEVICE_KEYS);
        if (dErr) return fail(`settingsState.devices: ${dErr}`);
        if (!isBoundedNonEmptyString(dev.deviceId)) return fail("settingsState.devices: invalid deviceId");
        if (typeof dev.platformName !== "string" || dev.platformName.length > 128) {
          return fail("settingsState.devices: invalid platformName");
        }
        if (!isSafeNonNegativeInt(dev.connectedAt)) return fail("settingsState.devices: invalid connectedAt");
        if (!isSafeNonNegativeInt(dev.lastActiveTime)) return fail("settingsState.devices: invalid lastActiveTime");
        if (typeof dev.current !== "boolean") return fail("settingsState.devices: invalid current");
      }
      if (!Array.isArray(p.diagnostics)) {
        return fail("settingsState payload: diagnostics must be an array");
      }
      for (const row of p.diagnostics) {
        if (!isPlainObject(row)) return fail("settingsState.diagnostics: item must be object");
        const rErr = hasOnlyKeys(row, SETTINGS_DIAG_KEYS);
        if (rErr) return fail(`settingsState.diagnostics: ${rErr}`);
        if (typeof row.label !== "string" || row.label.length > 128) {
          return fail("settingsState.diagnostics: invalid label");
        }
        if (typeof row.value !== "string" || row.value.length > 2048) {
          return fail("settingsState.diagnostics: invalid value");
        }
        if (!isOptionalBoolean(row, "fullWidth")) {
          return fail("settingsState.diagnostics: invalid fullWidth");
        }
      }
      if (typeof p.loading !== "boolean") {
        return fail("settingsState payload: invalid loading");
      }
      if (!isOptionalBoolean(p, "saving")) {
        return fail("settingsState payload: invalid saving");
      }
      if (!isOptionalBoundedString(p, "error", 4096)) {
        return fail("settingsState payload: invalid error");
      }
      if (!isOptionalBoundedString(p, "notice", 1024)) {
        return fail("settingsState payload: invalid notice");
      }
      return { ok: true, value: raw as unknown as SettingsStateMessage };
    }

    case "agentWorkbench": {
      const err = hasOnlyKeys(
        p,
        new Set(["threads", "liveTurns", "daemonConnected", "hostKind"]),
      );
      if (err) return fail(`agentWorkbench payload: ${err}`);
      if (!Array.isArray(p.threads) || !Array.isArray(p.liveTurns)) {
        return fail("agentWorkbench payload: invalid lists");
      }
      if (typeof p.daemonConnected !== "boolean") {
        return fail("agentWorkbench payload: invalid daemonConnected");
      }
      if (
        "hostKind" in p &&
        p.hostKind !== undefined &&
        p.hostKind !== "cheesedesk" &&
        p.hostKind !== "cheeseagentd"
      ) {
        return fail("agentWorkbench payload: invalid hostKind");
      }
      return { ok: true, value: raw as unknown as AgentWorkbenchMessage };
    }

    case "error": {
      const err = hasOnlyKeys(p, HOST_ERROR_KEYS);
      if (err) return fail(`error payload: ${err}`);
      if (!isOptionalNonEmptyBoundedString(p, "requestId")) {
        return fail("error payload: invalid requestId");
      }
      if (!isBoundedNonEmptyString(p.code)) {
        return fail("error payload: invalid code");
      }
      if (typeof p.message !== "string") {
        return fail("error payload: invalid message");
      }
      if (
        !Array.isArray(p.actions) ||
        !p.actions.every((a) => typeof a === "string" && ERROR_ACTIONS.has(a))
      ) {
        return fail("error payload: invalid actions");
      }
      return { ok: true, value: raw as unknown as HostErrorMessage };
    }

    default:
      return fail(`unsupported message type: "${raw.type}"`);
  }
}
