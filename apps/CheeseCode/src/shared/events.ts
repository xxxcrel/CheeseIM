/**
 * Webview <-> Host Protocol v1 contracts and strict runtime validators.
 *
 * Pure ECMAScript/TypeScript only: MUST NOT import vscode, react, node:*,
 * @cheeseim/sdk, or credential/secret types.
 */

export const PROTOCOL_VERSION = 1 as const;
export const MAX_EVENT_PAYLOAD_BYTES = 128 * 1024;
export const MAX_HOST_PAYLOAD_BYTES = 4 * 1024 * 1024;
export const MAX_DRAFT_CHARS = 32768;
export const MAX_ID_LENGTH = 256;

export type ViewKind = "conversations" | "chat" | "sideChat";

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
  | "manageProjectGroups"
  | "openSideChat"
  | "refreshConversations"
  | "shareCommit"
  | "shareLog"
  | "clearFilters";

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
}

export interface RedactionSummaryItem {
  category: string;
  count: number;
}

export interface SharePreviewProjection {
  previewId: string;
  kind: "code" | "commit" | "log";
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
export type OlderMessage = WebviewMessageBase<"older", { earliestSeq: number }>;
export type DraftMessage = WebviewMessageBase<
  "draft",
  { draftVersion: number; text: string }
>;
export type SendTextMessage = WebviewMessageBase<
  "sendText",
  { draftVersion: number }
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
export type UiActionMessage = WebviewMessageBase<
  "uiAction",
  { action: UiActionKind }
>;
export type LogPreviewEditMessage = WebviewMessageBase<
  "logPreviewEdit",
  { previewId: string; editedText: string }
>;

export type WebviewToHostMessage =
  | ReadyMessage
  | OpenMessage
  | OlderMessage
  | DraftMessage
  | SendTextMessage
  | RetryMessage
  | FocusMessage
  | AtBottomMessage
  | CancelPreviewMessage
  | LocateMessage
  | UiActionMessage
  | LogPreviewEditMessage;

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
  { items: ConversationProjection[]; loading: boolean; error?: string }
>;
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
export type HostErrorMessage = HostMessageBase<"error", HostErrorPayload>;

export type HostToWebviewMessage =
  | SessionStatusMessage
  | ConversationsMessage
  | MessagesMessage
  | DraftChangedMessage
  | SharePreviewMessage
  | HostErrorMessage;

export type ParseResult<T> =
  | { ok: true; value: T }
  | { ok: false; reason: string };

const utf8Encoder = new TextEncoder();

const VIEW_KINDS: ReadonlySet<string> = new Set<ViewKind>([
  "conversations",
  "chat",
  "sideChat",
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
  "manageProjectGroups",
  "openSideChat",
  "refreshConversations",
  "shareCommit",
  "shareLog",
  "clearFilters",
]);

const SHARE_KINDS: ReadonlySet<string> = new Set(["code", "commit", "log"]);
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
      const err = hasOnlyKeys(p, new Set(["draftVersion"]));
      if (err) return fail(`sendText payload: ${err}`);
      if (!isSafeNonNegativeInt(p.draftVersion)) {
        return fail("sendText payload: draftVersion must be a safe non-negative integer");
      }
      return { ok: true, value: raw as unknown as SendTextMessage };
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
  "isProjectGroup",
  "isDefaultProjectGroup",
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
  if (typeof item.isProjectGroup !== "boolean") {
    return "conversation item: invalid isProjectGroup";
  }
  if (typeof item.isDefaultProjectGroup !== "boolean") {
    return "conversation item: invalid isDefaultProjectGroup";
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
      return { ok: true, value: raw as unknown as SessionStatusMessage };
    }

    case "conversations": {
      const err = hasOnlyKeys(p, new Set(["items", "loading", "error"]));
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
      return { ok: true, value: raw as unknown as ConversationsMessage };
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
