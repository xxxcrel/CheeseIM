import { randomBytes } from "node:crypto";
import * as fs from "node:fs/promises";
import * as path from "node:path";
import * as vscode from "vscode";
import {
  CheeseHttpClient,
  CheeseSyncEngine,
  FriendRequestStatus,
  formatMediaPreview,
  HttpApiError,
  MemoryUserCacheStore,
  PlatformType,
  buildDirectConversationId,
  buildGroupConversationId,
  decodeImTokenClaims,
  isNotificationConversation,
  type CheeseSyncEngineOptions,
  type ConnectionStatus,
  type ConversationRecord,
  type GroupDetailRecord,
  type GroupMemberRecord,
  type GroupRecord,
  type MediaUploadInput,
  type MessageRecord,
  type RosterSnapshot,
  type SessionState,
  type SyncEngineListener,
  type UserBotRecord,
} from "@cheeseim/sdk";
import type { ConnectionPhase } from "../shared/events";
import { FileUserCacheStore } from "./cacheStore";
import type { AuthAccountSnapshot, EndpointPair, SessionService } from "./contracts";

const ACTIVE_ACCOUNT_REF_KEY = "cheeseim.activeAccountRef";
const TOKEN_SECRET_PREFIX = "cheeseim.token::";
const DEVICE_ID_KEY = "cheeseim.deviceId.v1";
const LAST_PHONE_KEY = "cheeseim.lastPhone.v1";
const MAX_AVATAR_BYTES = 5 * 1024 * 1024;
const SDK_LOCAL_MESSAGE_LIMIT = 200;
const AUTH_CONNECT_TIMEOUT_MS = 15_000;

interface LoginModeQuickPickItem extends vscode.QuickPickItem {
  mode: "phone" | "token";
}

interface ActiveAccountRef {
  apiBaseUrl: string;
  wsUrl: string;
  userId: string;
}

export type EndpointValidationResult =
  | {
      ok: true;
      endpoints: EndpointPair;
    }
  | {
      ok: false;
      configured: boolean;
      message: string;
    };

export type SessionEngineFactory = (
  endpoints: EndpointPair,
  listener: SyncEngineListener,
  options: CheeseSyncEngineOptions,
) => CheeseSyncEngine;

export interface SessionControllerOptions {
  engineFactory?: SessionEngineFactory;
  fetch?: CheeseSyncEngineOptions["fetch"];
  webSocket?: CheeseSyncEngineOptions["webSocket"];
  logger?: (message: string) => void;
  authConnectTimeoutMs?: number;
}

function isLoopbackHost(hostname: string): boolean {
  const lower = hostname.toLowerCase();
  return lower === "127.0.0.1" || lower === "localhost" || lower === "[::1]" || lower === "::1";
}

function canonicalizeApiBaseUrl(raw: string): { ok: true; value: string } | { ok: false; message: string } {
  let url: URL;
  try {
    url = new URL(raw);
  } catch {
    return { ok: false, message: "apiBaseUrl 格式无效，请输入完整 URL" };
  }
  if (url.username || url.password) {
    return { ok: false, message: "apiBaseUrl 不允许包含内嵌凭据（user:pass@）" };
  }
  const protocol = url.protocol.toLowerCase();
  if (protocol !== "https:" && protocol !== "http:") {
    return { ok: false, message: "apiBaseUrl 仅支持 https://（或本机 loopback 的 http://）" };
  }
  if (protocol === "http:" && !isLoopbackHost(url.hostname)) {
    return { ok: false, message: "非本机地址必须使用 https://（apiBaseUrl）" };
  }
  const host = url.host.toLowerCase();
  const pathname = url.pathname.replace(/\/+$/, "");
  return { ok: true, value: `${protocol}//${host}${pathname}` };
}

function canonicalizeWsUrl(raw: string): { ok: true; value: string } | { ok: false; message: string } {
  let url: URL;
  try {
    url = new URL(raw);
  } catch {
    return { ok: false, message: "wsUrl 格式无效，请输入完整 WebSocket URL" };
  }
  if (url.username || url.password) {
    return { ok: false, message: "wsUrl 不允许包含内嵌凭据（user:pass@）" };
  }
  const protocol = url.protocol.toLowerCase();
  if (protocol !== "wss:" && protocol !== "ws:") {
    return { ok: false, message: "wsUrl 仅支持 wss://（或本机 loopback 的 ws://）" };
  }
  if (protocol === "ws:" && !isLoopbackHost(url.hostname)) {
    return { ok: false, message: "非本机地址必须使用 wss://（wsUrl）" };
  }
  const host = url.host.toLowerCase();
  const pathname = url.pathname === "/" ? "" : url.pathname;
  return { ok: true, value: `${protocol}//${host}${pathname}${url.search}` };
}

export function validateEndpoints(rawApiBaseUrl: unknown, rawWsUrl: unknown): EndpointValidationResult {
  const api = typeof rawApiBaseUrl === "string" ? rawApiBaseUrl.trim() : "";
  const ws = typeof rawWsUrl === "string" ? rawWsUrl.trim() : "";
  if (!api || !ws) {
    return {
      ok: false,
      configured: false,
      message: "请先在设置中配置 cheeseim.apiBaseUrl 与 cheeseim.wsUrl",
    };
  }
  const apiResult = canonicalizeApiBaseUrl(api);
  if (!apiResult.ok) {
    return { ok: false, configured: true, message: apiResult.message };
  }
  const wsResult = canonicalizeWsUrl(ws);
  if (!wsResult.ok) {
    return { ok: false, configured: true, message: wsResult.message };
  }
  return {
    ok: true,
    endpoints: { apiBaseUrl: apiResult.value, wsUrl: wsResult.value },
  };
}

export function buildTokenSecretKey(endpoints: EndpointPair, userId: string): string {
  return (
    `${TOKEN_SECRET_PREFIX}` +
    `${encodeURIComponent(endpoints.apiBaseUrl)}::` +
    `${encodeURIComponent(endpoints.wsUrl)}::` +
    `${encodeURIComponent(userId)}`
  );
}

function stripBearerPrefix(raw: string): string {
  const trimmed = raw.trim();
  if (trimmed.toLowerCase().startsWith("bearer ")) {
    return trimmed.slice(7).trim();
  }
  return trimmed;
}

function isBusinessConversation(conv: ConversationRecord): boolean {
  if (isNotificationConversation(conv)) {
    return false;
  }
  if (conv.kind === "direct" && conv.conversationId.startsWith("s:")) {
    return true;
  }
  if (conv.kind === "group" && conv.conversationId.startsWith("g:")) {
    return true;
  }
  return false;
}

function earliestPositiveSeq(messages: readonly MessageRecord[]): number {
  let min = Number.MAX_SAFE_INTEGER;
  for (const m of messages) {
    if (m.seq > 0 && m.seq < min) {
      min = m.seq;
    }
  }
  return min === Number.MAX_SAFE_INTEGER ? 0 : min;
}

function maxPositiveSeq(messages: readonly MessageRecord[]): number {
  let max = 0;
  for (const m of messages) {
    if (m.seq > max) {
      max = m.seq;
    }
  }
  return max;
}

function mapConnectionStatusToPhase(status: ConnectionStatus): ConnectionPhase {
  switch (status) {
    case "connected":
      return "connected";
    case "connecting":
      return "connecting";
    case "authenticating":
      return "authenticating";
    case "reconnecting":
      return "reconnecting";
    case "disconnected":
    default:
      return "disconnected";
  }
}

function isValidAccountRef(value: unknown): value is ActiveAccountRef {
  if (typeof value !== "object" || value === null) {
    return false;
  }
  const ref = value as Record<string, unknown>;
  return (
    typeof ref.apiBaseUrl === "string" &&
    ref.apiBaseUrl.length > 0 &&
    typeof ref.wsUrl === "string" &&
    ref.wsUrl.length > 0 &&
    typeof ref.userId === "string" &&
    ref.userId.length > 0
  );
}

const MAX_UPLOAD_FILE_BYTES = 100 * 1024 * 1024;

function inferMimeFromFileName(fileName: string): string {
  const ext = path.extname(fileName).toLowerCase();
  switch (ext) {
    case ".png":
      return "image/png";
    case ".jpg":
    case ".jpeg":
      return "image/jpeg";
    case ".gif":
      return "image/gif";
    case ".webp":
      return "image/webp";
    case ".bmp":
      return "image/bmp";
    case ".webm":
      return "audio/webm";
    case ".mp3":
      return "audio/mpeg";
    case ".wav":
      return "audio/wav";
    case ".ogg":
      return "audio/ogg";
    case ".m4a":
      return "audio/mp4";
    case ".aac":
      return "audio/aac";
    case ".mp4":
      return "video/mp4";
    case ".mov":
      return "video/quicktime";
    case ".mkv":
      return "video/x-matroska";
    case ".pdf":
      return "application/pdf";
    case ".zip":
      return "application/zip";
    case ".json":
      return "application/json";
    case ".txt":
    case ".log":
    case ".md":
      return "text/plain";
    default:
      return "application/octet-stream";
  }
}

function createEmptyRoster(): RosterSnapshot {
  return {
    friends: [],
    incomingRequests: [],
    outgoingRequests: [],
    groups: [],
  };
}

export class SessionController implements SessionService {
  private readonly context: vscode.ExtensionContext;
  private readonly options: SessionControllerOptions;
  private readonly stateListeners = new Set<() => void>();
  private readonly rosterListeners = new Set<() => void>();
  private readonly messageListeners = new Set<(conversationId: string) => void>();
  private readonly groupDismissedListeners = new Set<(groupId: string, groupName?: string) => void>();
  private readonly disposables: vscode.Disposable[] = [];

  private epoch = 0;
  private disposed = false;
  private phase: ConnectionPhase = "signed_out";
  private endpoints: EndpointPair | undefined;
  private endpointsConfigured = false;
  private errorMessage: string | undefined;
  private canRetry = false;

  private activeUserId: string | undefined;
  private activeDisplayName: string | undefined;
  private avatar?: { ref: string; dataUrl?: string; pending?: Promise<void> };
  private readonly mediaAvatarCache = new Map<string, string>();
  private readonly mediaAvatarPending = new Map<string, Promise<string | undefined>>();
  private activeToken: string | null = null;
  private engine: CheeseSyncEngine | null = null;
  private authConfirmed = false;
  private roster: RosterSnapshot = createEmptyRoster();

  private startupPromise: Promise<void> | null = null;
  private startupEpoch = -1;

  private activeReadConvId = "";
  private readonly lastMarkedReadSeq = new Map<string, number>();
  private readonly loadOlderInFlight = new Map<
    string,
    Promise<{ added: number; hasMore: boolean; reachedLocalLimit: boolean }>
  >();
  private readonly catchUpInFlight = new Set<string>();
  private readonly trackedConversations = new Set<string>();
  private readonly syntheticGroups = new Map<string, ConversationRecord>();
  private readonly syntheticDirects = new Map<string, ConversationRecord>();
  private lastKnownPhase: ConnectionPhase = "signed_out";

  constructor(context: vscode.ExtensionContext, options: SessionControllerOptions = {}) {
    this.context = context;
    this.options = options;

    this.refreshEndpointConfig(false);

    const configSub = vscode.workspace.onDidChangeConfiguration((e) => {
      if (
        e.affectsConfiguration("cheeseim.apiBaseUrl") ||
        e.affectsConfiguration("cheeseim.wsUrl")
      ) {
        this.handleEndpointConfigChanged();
      }
    });
    this.disposables.push(configSub);
  }

  private log(message: string): void {
    this.options.logger?.(message);
  }

  private emitStateChange(): void {
    for (const listener of this.stateListeners) {
      try {
        listener();
      } catch {
        // Keep other listeners running.
      }
    }
  }

  private emitRosterChange(): void {
    for (const listener of this.rosterListeners) {
      try {
        listener();
      } catch {
        // Keep other listeners running.
      }
    }
  }

  private emitMessagesChange(conversationId: string): void {
    for (const listener of this.messageListeners) {
      try {
        listener(conversationId);
      } catch {
        // Keep other listeners running.
      }
    }
  }

  private emitGroupDismissed(groupId: string, groupName?: string): void {
    for (const listener of this.groupDismissedListeners) {
      try {
        listener(groupId, groupName);
      } catch {
        // Keep other listeners running.
      }
    }
  }

  private refreshEndpointConfig(clearOnInvalid: boolean): boolean {
    const config = vscode.workspace.getConfiguration("cheeseim");
    const rawApi = config.get<string>("apiBaseUrl", "");
    const rawWs = config.get<string>("wsUrl", "");
    const validation = validateEndpoints(rawApi, rawWs);
    const prevApi = this.endpoints?.apiBaseUrl;
    const prevWs = this.endpoints?.wsUrl;

    if (!validation.ok) {
      this.endpoints = undefined;
      this.endpointsConfigured = false;
      this.errorMessage = validation.configured ? validation.message : undefined;
      this.canRetry = false;
      if (clearOnInvalid && (prevApi || prevWs)) {
        return true;
      }
      return false;
    }

    this.endpoints = validation.endpoints;
    this.endpointsConfigured = true;
    const changed =
      prevApi !== undefined &&
      prevWs !== undefined &&
      (prevApi !== validation.endpoints.apiBaseUrl || prevWs !== validation.endpoints.wsUrl);
    if (!this.activeToken && !this.errorMessage) {
      this.errorMessage = undefined;
    }
    return changed;
  }

  private handleEndpointConfigChanged(): void {
    const prevApi = this.endpoints?.apiBaseUrl;
    const prevWs = this.endpoints?.wsUrl;
    const config = vscode.workspace.getConfiguration("cheeseim");
    const validation = validateEndpoints(
      config.get<string>("apiBaseUrl", ""),
      config.get<string>("wsUrl", ""),
    );

    const nextApi = validation.ok ? validation.endpoints.apiBaseUrl : undefined;
    const nextWs = validation.ok ? validation.endpoints.wsUrl : undefined;

    if (prevApi === nextApi && prevWs === nextWs) {
      return;
    }

    this.log("session.endpointChanged");
    void this.resetSessionState(
      "signed_out",
      validation.ok ? undefined : validation.configured ? validation.message : undefined,
      false,
      false,
    ).then(() => {
      if (validation.ok) {
        this.endpoints = validation.endpoints;
        this.endpointsConfigured = true;
      } else {
        this.endpoints = undefined;
        this.endpointsConfigured = false;
      }
      this.emitStateChange();
    });
  }

  private async resetSessionState(
    nextPhase: ConnectionPhase,
    nextError: string | undefined,
    canRetry: boolean,
    clearStoredSecret: boolean,
  ): Promise<void> {
    const prevEngine = this.engine;
    const prevEndpoints = this.endpoints;
    const prevUserId = this.activeUserId;

    this.epoch += 1;
    this.engine = null;
    this.authConfirmed = false;
    this.activeToken = null;
    this.avatar = undefined;
    this.mediaAvatarCache.clear();
    this.mediaAvatarPending.clear();
    this.activeUserId = undefined;
    this.activeDisplayName = undefined;
    this.activeReadConvId = "";
    this.startupPromise = null;
    this.startupEpoch = -1;
    this.lastMarkedReadSeq.clear();
    this.loadOlderInFlight.clear();
    this.catchUpInFlight.clear();
    this.trackedConversations.clear();
    this.syntheticGroups.clear();
    this.syntheticDirects.clear();
    this.roster = createEmptyRoster();

    this.phase = nextPhase;
    this.lastKnownPhase = nextPhase;
    this.errorMessage = nextError;
    this.canRetry = canRetry;

    if (prevEngine) {
      try {
        await prevEngine.stop(clearStoredSecret);
      } catch {
        // Ignore stop errors during transition.
      }
    }

    if (clearStoredSecret) {
      const ref = this.context.globalState.get<unknown>(ACTIVE_ACCOUNT_REF_KEY);
      if (isValidAccountRef(ref)) {
        await this.context.secrets.delete(
          buildTokenSecretKey({ apiBaseUrl: ref.apiBaseUrl, wsUrl: ref.wsUrl }, ref.userId),
        );
      }
      if (prevEndpoints && prevUserId) {
        await this.context.secrets.delete(buildTokenSecretKey(prevEndpoints, prevUserId));
      }
      await this.context.globalState.update(ACTIVE_ACCOUNT_REF_KEY, undefined);
    }

    this.emitRosterChange();
    this.emitStateChange();
  }

  private createEngine(
    endpoints: EndpointPair,
    originEpoch: number,
    onAuthSignal?: (ok: boolean, error?: string) => void,
  ): CheeseSyncEngine | null {
    const resolvedFetch =
      this.options.fetch ??
      (typeof globalThis.fetch === "function" ? globalThis.fetch.bind(globalThis) : undefined);
    const resolvedWebSocket =
      this.options.webSocket ??
      (typeof globalThis.WebSocket === "function"
        ? (globalThis.WebSocket as unknown as CheeseSyncEngineOptions["webSocket"])
        : undefined);

    if (!this.options.engineFactory) {
      if (!resolvedFetch || !resolvedWebSocket) {
        this.phase = "auth_error";
        this.errorMessage = "当前运行环境缺少 fetch 或 WebSocket 支持，无法连接 CheeseIM";
        this.canRetry = false;
        this.emitStateChange();
        return null;
      }
    }

    const listener: SyncEngineListener = {
      onConversationsChanged: () => {
        if (originEpoch !== this.epoch || !this.authConfirmed) return;
        this.emitStateChange();
      },
      onRosterChanged: (nextRoster) => {
        if (originEpoch !== this.epoch || !this.authConfirmed) return;
        this.roster = {
          friends: [...(nextRoster.friends ?? [])],
          incomingRequests: [...(nextRoster.incomingRequests ?? [])],
          outgoingRequests: [...(nextRoster.outgoingRequests ?? [])],
          groups: [...(nextRoster.groups ?? [])],
        };
        this.emitRosterChange();
        this.emitStateChange();
      },
      onMessagesChanged: (conversationId) => {
        if (originEpoch !== this.epoch || !this.authConfirmed) return;
        this.emitMessagesChange(conversationId);
        this.emitStateChange();
        void this.maybeReconcilePendingSends(originEpoch, conversationId);
      },
      onIncomingMessage: () => {
        // Deliberately do not append duplicate rows; rely on onMessagesChanged snapshots.
      },
      onConnectionChanged: (status) => {
        if (originEpoch !== this.epoch) return;
        const prevPhase = this.lastKnownPhase;
        const nextPhase = mapConnectionStatusToPhase(status);
        this.phase = nextPhase;
        this.lastKnownPhase = nextPhase;

        if (nextPhase === "connected") {
          this.errorMessage = undefined;
          this.canRetry = false;
          if (!this.authConfirmed) {
            this.authConfirmed = true;
            onAuthSignal?.(true);
          }
          if (prevPhase !== "connected") {
            void this.runReconnectCatchUp(originEpoch);
          }
        } else if (nextPhase === "reconnecting" || nextPhase === "disconnected") {
          // Preserve in-memory messages while offline, but revoke active read eligibility.
          this.activeReadConvId = "";
        }
        this.emitStateChange();
      },
      onProfileUpdated: (nickname, avatarRef) => {
        if (originEpoch !== this.epoch) return;
        if (avatarRef !== undefined) void this.resolveAvatar(avatarRef);
        if (nickname && nickname.trim()) {
          this.activeDisplayName = nickname.trim();
          this.emitStateChange();
        }
      },
      onMessageSendRejected: (payload) => {
        if (originEpoch !== this.epoch) return;
        const reason = payload.reason || `发送被拒绝 (${payload.code})`;
        this.log(`session.sendRejected code=${payload.code}`);
        void vscode.window.showErrorMessage(`CheeseIM: ${reason}`);
      },
      onGroupDismissed: (groupId, groupName) => {
        if (originEpoch !== this.epoch) return;
        this.log("session.groupDismissed");
        this.emitGroupDismissed(groupId, groupName);
        this.emitStateChange();
      },
      onForceLogout: (reason) => {
        if (originEpoch !== this.epoch) return;
        this.log("session.forceLogout");
        onAuthSignal?.(false, reason || "账号认证已失效，请重新登录");
        void this.resetSessionState(
          "auth_error",
          reason || "账号认证已失效，请重新登录",
          false,
          true,
        );
      },
      onCommandError: (err) => {
        if (originEpoch !== this.epoch) return;
        this.log(`session.commandError code=${err.code}`);
        if (!this.authConfirmed) {
          onAuthSignal?.(false, err.message || `认证失败 (${err.code})`);
        }
      },
      onError: (msg) => {
        if (originEpoch !== this.epoch) return;
        this.log("session.sdkError");
        if (!this.authConfirmed && msg) {
          this.errorMessage = msg;
        }
      },
      isConversationActivelyViewed: (conversationId) => {
        return (
          originEpoch === this.epoch &&
          this.authConfirmed &&
          this.phase === "connected" &&
          this.activeReadConvId === conversationId
        );
      },
    };

    const globalStoragePath = this.context.globalStorageUri?.fsPath?.trim();
    const hasPersistentCache = Boolean(globalStoragePath);
    const cacheStore = hasPersistentCache
      ? new FileUserCacheStore({
          storageDir: path.join(globalStoragePath!, "user-cache"),
          namespace: `${endpoints.apiBaseUrl}|${endpoints.wsUrl}`,
        })
      : new MemoryUserCacheStore();

    const engineOptions: CheeseSyncEngineOptions = {
      cacheStore,
      autoDeliveryAck: hasPersistentCache,
      fetch: resolvedFetch,
      webSocket: resolvedWebSocket,
    };

    if (this.options.engineFactory) {
      return this.options.engineFactory(endpoints, listener, engineOptions);
    }
    return new CheeseSyncEngine(endpoints, listener, engineOptions);
  }

  private async maybeReconcilePendingSends(originEpoch: number, conversationId: string): Promise<void> {
    if (originEpoch !== this.epoch || !this.engine || !this.activeUserId) {
      return;
    }
    const msgs = this.engine.getMessages(conversationId);
    const hasBrokerAccepted = msgs.some(
      (m) => m.senderId === this.activeUserId && m.deliveryState === "broker_accepted",
    );
    if (!hasBrokerAccepted) {
      return;
    }
    try {
      await this.engine.reconcilePendingSendStatus();
    } catch {
      this.log("session.reconcileFailed");
    }
  }

  private async runReconnectCatchUp(originEpoch: number): Promise<void> {
    if (originEpoch !== this.epoch || !this.engine || !this.authConfirmed) {
      return;
    }
    const conversations = this.getConversations();
    for (const conv of conversations) {
      if (!this.trackedConversations.has(conv.conversationId)) {
        continue;
      }
      const localMax = maxPositiveSeq(this.engine.getMessages(conv.conversationId));
      if (conv.maxSeq > localMax && !this.catchUpInFlight.has(conv.conversationId)) {
        this.catchUpInFlight.add(conv.conversationId);
        void this.engine
          .pullLatestMessages(conv.conversationId)
          .catch(() => {
            this.log("session.catchUpFailed");
          })
          .finally(() => {
            this.catchUpInFlight.delete(conv.conversationId);
            if (originEpoch === this.epoch) {
              this.emitMessagesChange(conv.conversationId);
              this.emitStateChange();
            }
          });
      }
    }
  }

  getEpoch(): number {
    return this.epoch;
  }

  getSnapshot(): AuthAccountSnapshot {
    return {
      epoch: this.epoch,
      phase: this.phase,
      userId: this.authConfirmed ? this.activeUserId : undefined,
      displayName: this.authConfirmed ? this.activeDisplayName : undefined,
      endpoints: this.endpoints ? { ...this.endpoints } : undefined,
      endpointsConfigured: this.endpointsConfigured,
      errorMessage: this.errorMessage,
      canRetry: this.canRetry,
    };
  }

  isConnected(): boolean {
    return this.authConfirmed && this.phase === "connected" && this.engine !== null;
  }

  getToken(): string | null {
    return this.authConfirmed ? this.activeToken : null;
  }

  getEngine(): CheeseSyncEngine | null {
    return this.authConfirmed ? this.engine : null;
  }

  getConversations(): ConversationRecord[] {
    if (!this.authConfirmed || !this.engine) {
      return [];
    }
    const filtered = this.engine.getConversations().filter(isBusinessConversation);
    const seen = new Set(filtered.map((c) => c.conversationId));
    for (const synth of this.syntheticGroups.values()) {
      if (!seen.has(synth.conversationId)) {
        filtered.push(synth);
        seen.add(synth.conversationId);
      }
    }
    for (const synth of this.syntheticDirects.values()) {
      if (!seen.has(synth.conversationId)) {
        filtered.push(synth);
        seen.add(synth.conversationId);
      }
    }
    return filtered;
  }

  getMessages(conversationId: string): MessageRecord[] {
    if (!this.authConfirmed || !this.engine) {
      return [];
    }
    return this.engine.getMessages(conversationId);
  }

  async ensureStarted(): Promise<void> {
    if (this.disposed) return;
    if (this.authConfirmed && this.engine) {
      return;
    }
    if (this.startupPromise && this.startupEpoch === this.epoch) {
      return this.startupPromise;
    }

    const originEpoch = this.epoch;
    this.startupEpoch = originEpoch;
    this.startupPromise = this.doStartup(originEpoch).finally(() => {
      if (this.startupEpoch === originEpoch) {
        this.startupPromise = null;
      }
    });
    return this.startupPromise;
  }

  private async doStartup(originEpoch: number): Promise<void> {
    const startTs = Date.now();
    this.refreshEndpointConfig(false);
    if (!this.endpoints) {
      if (originEpoch === this.epoch) {
        this.phase = "signed_out";
        this.emitStateChange();
      }
      return;
    }

    const ref = this.context.globalState.get<unknown>(ACTIVE_ACCOUNT_REF_KEY);
    if (!isValidAccountRef(ref)) {
      if (originEpoch === this.epoch) {
        this.phase = "signed_out";
        this.emitStateChange();
      }
      return;
    }

    // Never reuse a token across different endpoints.
    if (
      ref.apiBaseUrl !== this.endpoints.apiBaseUrl ||
      ref.wsUrl !== this.endpoints.wsUrl
    ) {
      this.log("session.startupEndpointMismatch");
      if (originEpoch === this.epoch) {
        this.phase = "signed_out";
        this.errorMessage = undefined;
        this.emitStateChange();
      }
      return;
    }

    const secretKey = buildTokenSecretKey(this.endpoints, ref.userId);
    const storedToken = await this.context.secrets.get(secretKey);
    if (originEpoch !== this.epoch || !storedToken) {
      if (originEpoch === this.epoch && !storedToken) {
        this.phase = "signed_out";
        this.emitStateChange();
      }
      return;
    }

    let claims;
    try {
      claims = decodeImTokenClaims(storedToken);
    } catch {
      await this.context.secrets.delete(secretKey);
      await this.context.globalState.update(ACTIVE_ACCOUNT_REF_KEY, undefined);
      if (originEpoch === this.epoch) {
        this.phase = "auth_error";
        this.errorMessage = "已保存的 Token 格式无效，请重新登录";
        this.emitStateChange();
      }
      return;
    }

    if (claims.exp !== undefined && claims.exp * 1000 <= Date.now()) {
      await this.context.secrets.delete(secretKey);
      await this.context.globalState.update(ACTIVE_ACCOUNT_REF_KEY, undefined);
      if (originEpoch === this.epoch) {
        this.phase = "auth_error";
        this.errorMessage = "已保存的 Token 已过期，请重新登录";
        this.emitStateChange();
      }
      return;
    }

    await this.startEngineWithToken(
      this.endpoints,
      storedToken,
      claims.sub,
      claims.did,
      claims.pid,
      originEpoch,
      false,
    );
    this.log(`session.startup durationMs=${Date.now() - startTs}`);
  }

  private async getOrCreateDeviceId(): Promise<string> {
    const existing = this.context.globalState.get<unknown>(DEVICE_ID_KEY);
    if (typeof existing === "string" && existing.trim().length > 0) {
      return existing.trim();
    }
    // Intentionally never registered with setKeysForSync so each machine keeps a unique deviceId.
    const created = `vscode-${randomBytes(4).toString("hex")}`;
    await this.context.globalState.update(DEVICE_ID_KEY, created);
    return created;
  }

  private async startEngineWithToken(
    endpoints: EndpointPair,
    token: string,
    userId: string,
    deviceId: string,
    platformId: number,
    originEpoch: number,
    persistOnAuth: boolean,
    displayName?: string,
    loginMode: "token" | "phone" = "token",
    sessionId?: string,
    expireAt?: number,
  ): Promise<boolean> {
    const resolvedDisplayName = displayName?.trim() || userId;
    this.phase = "connecting";
    this.lastKnownPhase = "connecting";
    this.errorMessage = undefined;
    this.canRetry = false;
    this.activeUserId = userId;
    this.activeDisplayName = resolvedDisplayName;
    this.activeToken = token;
    this.authConfirmed = false;
    this.emitStateChange();

    let resolveAuth!: (result: { ok: boolean; error?: string }) => void;
    let authSettled = false;
    const authPromise = new Promise<{ ok: boolean; error?: string }>((resolve) => {
      resolveAuth = (result) => {
        if (!authSettled) {
          authSettled = true;
          resolve(result);
        }
      };
    });

    const engine = this.createEngine(endpoints, originEpoch, (ok, error) => {
      resolveAuth({ ok, error });
    });
    if (!engine) {
      return false;
    }

    this.engine = engine;
    const timeoutMs = this.options.authConnectTimeoutMs ?? AUTH_CONNECT_TIMEOUT_MS;
    const timeoutHandle = setTimeout(() => {
      resolveAuth({ ok: false, error: "连接或鉴权超时，请检查服务端地址与网络" });
    }, timeoutMs);

    const sessionState: SessionState = {
      token,
      userId,
      deviceId: deviceId || `vscode-${Date.now()}`,
      platformId: Number.isFinite(platformId) ? platformId : PlatformType.CLI,
      nickname: resolvedDisplayName,
      sessionId,
      expireAt,
      loginMode,
    };

    try {
      const startCall = engine.start(sessionState).catch((err: unknown) => {
        const msg = err instanceof Error ? err.message : "启动同步引擎失败";
        resolveAuth({ ok: false, error: msg });
      });

      const authResult = await authPromise;
      clearTimeout(timeoutHandle);

      if (originEpoch !== this.epoch) {
        return false;
      }

      if (!authResult.ok) {
        this.log("session.authFailed");
        await engine.stop(false).catch(() => {});
        if (originEpoch === this.epoch) {
          this.engine = null;
          this.authConfirmed = false;
          this.activeToken = null;
          this.activeUserId = undefined;
          this.activeDisplayName = undefined;
          this.phase = "auth_error";
          this.errorMessage = authResult.error || "认证失败";
          this.canRetry = true;
          this.emitStateChange();
        }
        return false;
      }

      this.authConfirmed = true;
      if (persistOnAuth) {
        const secretKey = buildTokenSecretKey(endpoints, userId);
        await this.context.secrets.store(secretKey, token);
        const ref: ActiveAccountRef = {
          apiBaseUrl: endpoints.apiBaseUrl,
          wsUrl: endpoints.wsUrl,
          userId,
        };
        await this.context.globalState.update(ACTIVE_ACCOUNT_REF_KEY, ref);
      }

      // Ensure initial HTTP bootstrap has settled without letting stale errors overwrite state.
      await startCall;
      if (originEpoch !== this.epoch) {
        return false;
      }
      this.emitStateChange();
      return true;
    } catch (err) {
      clearTimeout(timeoutHandle);
      await engine.stop(false).catch(() => {});
      if (originEpoch === this.epoch) {
        this.engine = null;
        this.authConfirmed = false;
        this.activeToken = null;
        this.phase = "auth_error";
        this.errorMessage = err instanceof Error ? err.message : "连接失败";
        this.canRetry = true;
        this.emitStateChange();
      }
      return false;
    }
  }

  async signInInteractive(): Promise<boolean> {
    this.refreshEndpointConfig(false);
    if (!this.endpoints) {
      void vscode.window.showWarningMessage(
        this.errorMessage || "请先配置 CheeseIM 服务端地址（apiBaseUrl 与 wsUrl）。",
      );
      await vscode.commands.executeCommand("workbench.action.openSettings", "cheeseim");
      return false;
    }

    const items: LoginModeQuickPickItem[] = [
      {
        label: "手机号登录（测试模式）",
        description: "6~20 位手机号 + 密码后 6 位（与 CheeseWeb 一致）",
        mode: "phone",
      },
      {
        label: "IM Token 登录",
        description: "直接粘贴服务端签发的 HS256 IM Token",
        mode: "token",
      },
    ];

    const choice = await vscode.window.showQuickPick(items, {
      title: "CheeseIM 登录",
      placeHolder: "选择登录方式",
      ignoreFocusOut: true,
    });

    if (!choice) {
      return false;
    }

    if (choice.mode === "phone") {
      return this.signInWithPhoneInteractive(this.endpoints);
    }
    return this.signInWithTokenInteractive(this.endpoints);
  }

  private async signInWithPhoneInteractive(endpoints: EndpointPair): Promise<boolean> {
    const lastPhone = this.context.globalState.get<string>(LAST_PHONE_KEY) ?? "";
    const rawPhone = await vscode.window.showInputBox({
      title: "CheeseIM 手机号登录（测试模式）",
      prompt: "请输入 6~20 位纯数字手机号",
      placeHolder: "例如 13800000001",
      value: lastPhone,
      ignoreFocusOut: true,
      validateInput: (value) =>
        /^\d{6,20}$/.test(value.trim()) ? null : "请输入 6~20 位纯数字手机号",
    });

    if (rawPhone === undefined) {
      return false;
    }
    const phone = rawPhone.trim();
    if (!/^\d{6,20}$/.test(phone)) {
      void vscode.window.showErrorMessage("CheeseIM: 请输入 6~20 位纯数字手机号");
      return false;
    }

    const rawPassword = await vscode.window.showInputBox({
      title: "CheeseIM 手机号登录（测试模式）",
      prompt: "测试模式默认密码为手机号后 6 位",
      placeHolder: "请输入手机号后 6 位",
      password: true,
      ignoreFocusOut: true,
      validateInput: (value) =>
        value.trim() === phone.slice(-6)
          ? null
          : "密码错误（测试模式默认密码为手机号后 6 位）",
    });

    if (rawPassword === undefined) {
      return false;
    }
    const password = rawPassword.trim();
    if (password !== phone.slice(-6)) {
      void vscode.window.showErrorMessage(
        "CheeseIM: 密码错误（测试模式默认密码为手机号后 6 位）",
      );
      return false;
    }

    const config = vscode.workspace.getConfiguration("cheeseim");
    const devServerApiSecret = config.get<string>("devServerApiSecret")?.trim();
    if (!devServerApiSecret) {
      void vscode.window.showErrorMessage(
        "CheeseIM: 手机号快捷登录仅用于本地 standalone 开发，请先在设置中配置 cheeseim.devServerApiSecret（与服务端 CHEESEIM_SERVER_API_SECRET 一致），或改用标准 Token 登录。",
      );
      return false;
    }
    const deviceId = await this.getOrCreateDeviceId();

    const resolvedFetch =
      this.options.fetch ??
      (typeof globalThis.fetch === "function" ? globalThis.fetch.bind(globalThis) : undefined);
    if (!resolvedFetch) {
      void vscode.window.showErrorMessage(
        "CheeseIM: 当前运行环境缺少 fetch 支持，无法执行手机号登录",
      );
      return false;
    }

    const httpClient = new CheeseHttpClient(endpoints.apiBaseUrl, { fetch: resolvedFetch });
    let loginResult;
    try {
      loginResult = await httpClient.loginWithPhone(
        devServerApiSecret,
        phone,
        password,
        deviceId,
        PlatformType.WEB,
      );
    } catch (err) {
      const isSecretError =
        err instanceof HttpApiError &&
        (err.code === 1009 || err.status === 401 || err.status === 403);
      if (isSecretError) {
        void vscode.window.showErrorMessage(
          `CheeseIM: 手机号登录鉴权失败（错误码 ${err.code || err.status}），请检查设置项 cheeseim.devServerApiSecret 是否与服务端 CHEESEIM_SERVER_API_SECRET 一致。`,
        );
      } else {
        void vscode.window.showErrorMessage(
          `CheeseIM: 手机号登录失败 — ${err instanceof Error ? err.message : String(err)}`,
        );
      }
      return false;
    }

    let sessionId: string | undefined;
    try {
      sessionId = decodeImTokenClaims(loginResult.token).jti;
    } catch {
      // Optional jti claim.
    }

    await this.context.globalState.update(LAST_PHONE_KEY, phone);

    return this.commitSignInWithToken(
      endpoints,
      loginResult.token,
      loginResult.userId,
      deviceId,
      PlatformType.WEB,
      loginResult.nickname,
      "phone",
      sessionId,
      loginResult.expireAt,
    );
  }

  private async signInWithTokenInteractive(endpoints: EndpointPair): Promise<boolean> {
    const rawInput = await vscode.window.showInputBox({
      title: "CheeseIM Token 登录",
      prompt: "请输入有效的 IM Token（支持可选 Bearer 前缀）",
      placeHolder: "eyJhbGciOi...",
      password: true,
      ignoreFocusOut: true,
    });

    if (rawInput === undefined) {
      // Cancelled — never overwrite existing credentials.
      return false;
    }

    const token = stripBearerPrefix(rawInput);
    if (!token) {
      void vscode.window.showErrorMessage("CheeseIM: Token 不能为空");
      return false;
    }

    let claims;
    try {
      claims = decodeImTokenClaims(token);
    } catch (err) {
      void vscode.window.showErrorMessage(
        `CheeseIM: ${err instanceof Error ? err.message : "Token 解析失败"}`,
      );
      return false;
    }

    if (claims.exp !== undefined && claims.exp * 1000 <= Date.now()) {
      void vscode.window.showErrorMessage("CheeseIM: 该 Token 已过期，请重新签发后再登录");
      return false;
    }

    return this.commitSignInWithToken(
      endpoints,
      token,
      claims.sub,
      claims.did,
      claims.pid,
      undefined,
      "token",
      claims.jti,
      claims.exp !== undefined ? claims.exp * 1000 : undefined,
    );
  }

  private async commitSignInWithToken(
    endpoints: EndpointPair,
    token: string,
    userId: string,
    deviceId: string,
    platformId: number,
    displayName?: string,
    loginMode: "token" | "phone" = "token",
    sessionId?: string,
    expireAt?: number,
  ): Promise<boolean> {
    // Wait for WS AUTH confirmation BEFORE persisting credentials or revealing new account data.
    const prevEngine = this.engine;
    this.epoch += 1;
    const loginEpoch = this.epoch;
    this.engine = null;
    this.avatar = undefined;
    this.mediaAvatarCache.clear();
    this.mediaAvatarPending.clear();
    this.authConfirmed = false;
    this.activeReadConvId = "";
    this.startupPromise = null;
    this.startupEpoch = -1;
    this.lastMarkedReadSeq.clear();
    this.loadOlderInFlight.clear();
    this.catchUpInFlight.clear();
    this.trackedConversations.clear();
    this.syntheticGroups.clear();
    this.syntheticDirects.clear();
    this.roster = createEmptyRoster();

    if (prevEngine) {
      await prevEngine.stop(false).catch(() => {});
    }

    if (loginEpoch !== this.epoch) {
      return false;
    }

    const ok = await this.startEngineWithToken(
      endpoints,
      token,
      userId,
      deviceId,
      platformId,
      loginEpoch,
      true,
      displayName,
      loginMode,
      sessionId,
      expireAt,
    );

    if (!ok && loginEpoch === this.epoch) {
      void vscode.window.showErrorMessage(
        `CheeseIM: 登录失败 — ${this.errorMessage || "认证未通过"}`,
      );
    }
    return ok;
  }

  async signOutInteractive(): Promise<void> {
    const tokenSnapshot = this.activeToken;
    const httpSnapshot = this.engine?.http ?? null;

    await this.resetSessionState("signed_out", undefined, false, true);

    if (tokenSnapshot && httpSnapshot) {
      try {
        await httpSnapshot.logout(tokenSnapshot);
      } catch {
        this.log("session.remoteLogoutUnconfirmed");
        void vscode.window.showInformationMessage("已在本机退出，服务端注销未确认");
      }
    }
  }

  async openConversation(conversationId: string): Promise<MessageRecord[]> {
    if (!this.authConfirmed || !this.engine) {
      return [];
    }
    const originEpoch = this.epoch;
    this.trackedConversations.add(conversationId);
    const messages = await this.engine.pullLatestMessages(conversationId);
    if (originEpoch !== this.epoch) {
      return [];
    }
    this.emitMessagesChange(conversationId);
    this.emitStateChange();
    return messages;
  }

  async loadOlderMessages(
    conversationId: string,
  ): Promise<{ added: number; hasMore: boolean; reachedLocalLimit: boolean }> {
    if (!this.authConfirmed || !this.engine) {
      return { added: 0, hasMore: false, reachedLocalLimit: false };
    }
    const existingFlight = this.loadOlderInFlight.get(conversationId);
    if (existingFlight) {
      return existingFlight;
    }

    const originEpoch = this.epoch;
    const engine = this.engine;
    const promise = (async () => {
      const beforeMsgs = engine.getMessages(conversationId);
      const beforeEarliest = earliestPositiveSeq(beforeMsgs);
      const result = await engine.loadOlderMessages(conversationId);
      if (originEpoch !== this.epoch) {
        return { added: 0, hasMore: false, reachedLocalLimit: false };
      }
      const afterMsgs = engine.getMessages(conversationId);
      const afterEarliest = earliestPositiveSeq(afterMsgs);

      const stalled = beforeEarliest > 0 && afterEarliest >= beforeEarliest;
      const reachedLocalLimit =
        stalled && afterMsgs.length >= SDK_LOCAL_MESSAGE_LIMIT && afterEarliest > 1;
      const hasMore = result.hasMore && !stalled;

      this.emitMessagesChange(conversationId);
      return {
        added: result.added,
        hasMore,
        reachedLocalLimit,
      };
    })().finally(() => {
      if (this.loadOlderInFlight.get(conversationId) === promise) {
        this.loadOlderInFlight.delete(conversationId);
      }
    });

    this.loadOlderInFlight.set(conversationId, promise);
    return promise;
  }

  async sendText(conversationId: string, text: string, replyTo?: { serverMsgId: string; preview: string }): Promise<MessageRecord> {
    if (!this.isConnected() || !this.engine) {
      throw new Error("当前未连接到服务端，无法发送消息");
    }
    const originEpoch = this.epoch;
    this.trackedConversations.add(conversationId);
    const target = replyTo && this.getMessages(conversationId).find(m => m.serverMsgId === replyTo.serverMsgId);
    if (replyTo && (!target || target.revoked)) throw new Error("引用的消息已撤回或不在当前会话");
    const sent = target
      ? await this.engine.sendTextMessage(conversationId, text, {
          serverMsgId: target.serverMsgId,
          preview: formatMediaPreview(target.contentType, target.text).slice(0, 80),
        })
      : await this.engine.sendTextMessage(conversationId, text);
    if (originEpoch === this.epoch) {
      // Do not clobber newer snapshots from SDK listeners; just trigger refresh.
      this.emitMessagesChange(conversationId);
      this.emitStateChange();
    }
    return sent;
  }

  async sendAttachmentFile(
    conversationId: string,
    filePath: string,
  ): Promise<MessageRecord> {
    if (!this.isConnected() || !this.engine) {
      throw new Error("当前未连接到服务端，无法发送附件");
    }
    const stat = await fs.stat(filePath);
    if (!stat.isFile()) {
      throw new Error("仅支持发送普通文件");
    }
    if (stat.size <= 0) {
      throw new Error("不能发送空文件");
    }
    if (stat.size > MAX_UPLOAD_FILE_BYTES) {
      throw new Error("单次发送附件不能超过 100 MB");
    }

    const fileName = path.basename(filePath);
    const mimeType = inferMimeFromFileName(fileName);
    const data = await fs.readFile(filePath);
    const blob = new Blob([data], { type: mimeType }) as MediaUploadInput;
    Object.defineProperty(blob, "name", {
      value: fileName,
      configurable: true,
    });

    const originEpoch = this.epoch;
    this.trackedConversations.add(conversationId);
    const sent = await this.engine.sendMediaFile(conversationId, blob);
    if (originEpoch === this.epoch) {
      this.emitMessagesChange(conversationId);
      this.emitStateChange();
    }
    return sent;
  }

  async fetchAttachmentBytes(
    attachmentId: string,
    variant: "thumbnail" | "original" = "original",
    maxBytes: number = MAX_UPLOAD_FILE_BYTES,
  ): Promise<{ bytes: Uint8Array; mimeType: string }> {
    if (!this.authConfirmed || !this.engine) {
      throw new Error("当前未登录，无法获取附件");
    }
    const cleanId = attachmentId.trim();
    if (!cleanId) {
      throw new Error("无效的附件 ID");
    }
    let downloadUrl = await this.engine.getMediaDownloadUrl(cleanId, variant);
    if (!downloadUrl && variant !== "original") {
      downloadUrl = await this.engine.getMediaDownloadUrl(cleanId, "original");
    }
    if (!downloadUrl) {
      throw new Error("无法获取附件下载授权或附件已失效");
    }

    const resolvedFetch =
      this.options.fetch ??
      (typeof globalThis.fetch === "function" ? globalThis.fetch.bind(globalThis) : undefined);
    if (!resolvedFetch) {
      throw new Error("当前运行环境缺少 fetch 支持，无法下载附件");
    }

    const resp = await resolvedFetch(downloadUrl, { method: "GET" });
    if (!resp.ok) {
      throw new Error(`下载附件失败 (HTTP ${resp.status})`);
    }
    const contentLengthHeader = resp.headers?.get?.("content-length");
    if (contentLengthHeader) {
      const declaredSize = Number(contentLengthHeader);
      if (Number.isFinite(declaredSize) && declaredSize > maxBytes) {
        throw new Error(`附件体积超过内联预览上限（${Math.round(maxBytes / (1024 * 1024))} MB），请点击保存下载`);
      }
    }
    const arrayBuffer = await resp.arrayBuffer();
    const bytes = new Uint8Array(arrayBuffer);
    if (bytes.byteLength > maxBytes) {
      throw new Error(`附件体积超过内联预览上限（${Math.round(maxBytes / (1024 * 1024))} MB），请点击保存下载`);
    }
    const headerMime = (resp.headers?.get?.("content-type") || "")
      .split(";")[0]
      .trim()
      .toLowerCase();
    return {
      bytes,
      mimeType: headerMime || "application/octet-stream",
    };
  }

  async retryFailedMessage(conversationId: string, clientMsgId: string): Promise<MessageRecord> {
    if (!this.isConnected() || !this.engine || !this.activeUserId) {
      throw new Error("当前未连接到服务端，无法重试发送");
    }
    const conv = this.getConversations().find((c) => c.conversationId === conversationId);
    if (conv && conv.kind === "group" && conv.dismissed) {
      throw new Error("该群聊已解散，无法重试发送");
    }

    let msgs = this.engine.getMessages(conversationId);
    let target = msgs.find(
      (m) => m.senderId === this.activeUserId && m.clientMsgId === clientMsgId,
    );

    if (!target || target.deliveryState !== "failed") {
      await this.engine.pullLatestMessages(conversationId);
      msgs = this.engine.getMessages(conversationId);
      target = msgs.find(
        (m) => m.senderId === this.activeUserId && m.clientMsgId === clientMsgId,
      );
    }

    if (!target) {
      throw new Error("未找到待重试的消息");
    }
    if (target.revoked) {
      throw new Error("该消息已撤回，无法重试");
    }
    if (target.deliveryState !== "failed") {
      throw new Error("该消息当前不是失败状态，无需重试");
    }

    const retried = await this.engine.retryFailedMessage(conversationId, clientMsgId);
    this.emitMessagesChange(conversationId);
    this.emitStateChange();
    return retried;
  }

  async listJoinedGroups(): Promise<GroupRecord[]> {
    if (!this.authConfirmed || !this.engine || !this.activeToken) {
      return [];
    }
    return this.engine.http.listGroups(this.activeToken);
  }

  getRoster(): RosterSnapshot {
    if (!this.authConfirmed || !this.engine) {
      return createEmptyRoster();
    }
    return {
      friends: [...this.roster.friends],
      incomingRequests: [...this.roster.incomingRequests],
      outgoingRequests: [...this.roster.outgoingRequests],
      groups: [...this.roster.groups],
    };
  }

  async refreshRoster(): Promise<RosterSnapshot> {
    if (!this.authConfirmed || !this.engine || !this.activeToken) {
      return createEmptyRoster();
    }
    const originEpoch = this.epoch;
    let next: RosterSnapshot;
    if (typeof this.engine.refreshRoster === "function") {
      next = await this.engine.refreshRoster();
    } else {
      const token = this.activeToken;
      const [friends, incomingRequests, outgoingRequests, groups] = await Promise.all([
        typeof this.engine.http.listFriends === "function"
          ? this.engine.http.listFriends(token).catch(() => this.roster.friends)
          : Promise.resolve(this.roster.friends),
        typeof this.engine.http.listIncomingFriendRequests === "function"
          ? this.engine.http.listIncomingFriendRequests(token).catch(() => this.roster.incomingRequests)
          : Promise.resolve(this.roster.incomingRequests),
        typeof this.engine.http.listOutgoingFriendRequests === "function"
          ? this.engine.http.listOutgoingFriendRequests(token).catch(() => this.roster.outgoingRequests)
          : Promise.resolve(this.roster.outgoingRequests),
        typeof this.engine.http.listGroups === "function"
          ? this.engine.http.listGroups(token).catch(() => this.roster.groups)
          : Promise.resolve(this.roster.groups),
      ]);
      next = { friends, incomingRequests, outgoingRequests, groups };
    }
    if (originEpoch !== this.epoch) {
      return createEmptyRoster();
    }
    this.roster = {
      friends: [...(next.friends ?? [])],
      incomingRequests: [...(next.incomingRequests ?? [])],
      outgoingRequests: [...(next.outgoingRequests ?? [])],
      groups: [...(next.groups ?? [])],
    };
    this.emitRosterChange();
    this.emitStateChange();
    return this.getRoster();
  }

  async sendFriendRequest(friendUserId: string, requestMessage: string): Promise<void> {
    if (!this.isConnected() || !this.engine || !this.activeToken) {
      throw new Error("当前未连接到服务端，无法发送好友申请");
    }
    const target = friendUserId.trim();
    if (!target) {
      throw new Error("对方用户 ID 不能为空");
    }
    if (this.activeUserId && target === this.activeUserId) {
      throw new Error("不能添加自己为好友");
    }
    await this.engine.http.sendFriendRequest(
      this.activeToken,
      target,
      requestMessage.trim(),
    );
    await this.refreshRoster().catch(() => {});
  }

  async acceptFriendRequest(friendUserId: string): Promise<void> {
    if (!this.isConnected() || !this.engine || !this.activeToken) {
      throw new Error("当前未连接到服务端，无法同意好友申请");
    }
    const target = friendUserId.trim();
    if (!target) {
      throw new Error("申请人用户 ID 不能为空");
    }
    await this.engine.http.acceptFriendRequest(this.activeToken, target);
    await this.refreshRoster().catch(() => {});
  }

  async rejectFriendRequest(friendUserId: string): Promise<void> {
    if (!this.isConnected() || !this.engine || !this.activeToken) {
      throw new Error("当前未连接到服务端，无法拒绝好友申请");
    }
    const target = friendUserId.trim();
    if (!target) {
      throw new Error("申请人用户 ID 不能为空");
    }
    await this.engine.http.rejectFriendRequest(this.activeToken, target);
    await this.refreshRoster().catch(() => {});
  }

  async cancelFriendRequest(friendUserId: string): Promise<void> {
    if (!this.isConnected() || !this.engine || !this.activeToken) {
      throw new Error("当前未连接到服务端，无法撤回好友申请");
    }
    const target = friendUserId.trim();
    if (!target) {
      throw new Error("对方用户 ID 不能为空");
    }
    await this.engine.http.cancelFriendRequest(this.activeToken, target);
    await this.refreshRoster().catch(() => {});
  }

  async createGroup(
    groupName: string,
    memberUserIds: string[],
  ): Promise<GroupDetailRecord> {
    if (!this.isConnected() || !this.engine || !this.activeToken) {
      throw new Error("当前未连接到服务端，无法创建群聊");
    }
    const cleanName = groupName.trim();
    if (!cleanName) {
      throw new Error("群聊名称不能为空");
    }
    const cleanMembers = Array.from(
      new Set(memberUserIds.map((id) => id.trim()).filter(Boolean)),
    );
    const created = await this.engine.http.createGroup(this.activeToken, {
      groupName: cleanName,
      memberUserIds: cleanMembers,
    });
    if (typeof this.engine.bootstrapHttp === "function") {
      await this.engine.bootstrapHttp().catch(() => {});
    }
    await this.refreshRoster().catch(() => {});
    this.ensureGroupConversation(created.groupId, created.groupName || cleanName);
    return created;
  }

  ensureDirectConversation(targetUserId: string, title?: string): ConversationRecord | null {
    if (!this.authConfirmed || !this.engine || !this.activeUserId) {
      return null;
    }
    const trimmedTarget = targetUserId.trim();
    if (!trimmedTarget) {
      return null;
    }
    const conversationId = buildDirectConversationId(this.activeUserId, trimmedTarget);
    const friend = this.roster.friends.find((f) => f.userId === trimmedTarget);
    const resolvedTitle = title?.trim() || friend?.displayName || trimmedTarget;

    if (typeof this.engine.ensureConversationRecord === "function") {
      const ensured = this.engine.ensureConversationRecord(conversationId, resolvedTitle);
      this.syntheticDirects.delete(conversationId);
      this.emitStateChange();
      return ensured;
    }

    const existing = this.engine
      .getConversations()
      .find((c) => c.conversationId === conversationId);
    if (existing) {
      this.syntheticDirects.delete(conversationId);
      return existing;
    }
    const cached = this.syntheticDirects.get(conversationId);
    if (cached) {
      if (resolvedTitle && cached.title !== resolvedTitle) {
        const updated = { ...cached, title: resolvedTitle };
        this.syntheticDirects.set(conversationId, updated);
        this.emitStateChange();
        return updated;
      }
      return cached;
    }
    const now = Date.now();
    const synth: ConversationRecord = {
      conversationId,
      conversationType: 1,
      targetId: trimmedTarget,
      kind: "direct",
      title: resolvedTitle,
      subtitle: "",
      lastMessagePreview: "",
      lastMessageTime: now,
      unreadCount: 0,
      pinned: false,
      receiveOpt: 0,
      notification: false,
      readSeq: 0,
      maxSeq: 0,
      peerReadSeq: 0,
      peerDeliveredSeq: 0,
      updatedAt: now,
    };
    this.syntheticDirects.set(conversationId, synth);
    this.emitStateChange();
    return synth;
  }

  ensureGroupConversation(groupId: string, groupName: string): ConversationRecord | null {
    if (!this.authConfirmed || !this.engine) {
      return null;
    }
    const trimmedId = groupId.trim();
    if (!trimmedId) {
      return null;
    }
    const conversationId = trimmedId.startsWith("g:")
      ? trimmedId
      : buildGroupConversationId(trimmedId);
    const rawGroupId = conversationId.slice(2);

    if (typeof this.engine.ensureConversationRecord === "function") {
      const ensured = this.engine.ensureConversationRecord(
        conversationId,
        groupName || rawGroupId,
      );
      this.syntheticGroups.delete(conversationId);
      this.emitStateChange();
      return ensured;
    }

    const existing = this.engine
      .getConversations()
      .find((c) => c.conversationId === conversationId);
    if (existing) {
      this.syntheticGroups.delete(conversationId);
      return existing;
    }
    const cached = this.syntheticGroups.get(conversationId);
    if (cached) {
      if (groupName && cached.title !== groupName) {
        const updated = { ...cached, title: groupName };
        this.syntheticGroups.set(conversationId, updated);
        this.emitStateChange();
        return updated;
      }
      return cached;
    }
    const now = Date.now();
    const synth: ConversationRecord = {
      conversationId,
      conversationType: 2,
      targetId: rawGroupId,
      kind: "group",
      title: groupName || rawGroupId,
      subtitle: "",
      lastMessagePreview: "",
      lastMessageTime: now,
      unreadCount: 0,
      pinned: false,
      receiveOpt: 0,
      notification: false,
      readSeq: 0,
      maxSeq: 0,
      peerReadSeq: 0,
      peerDeliveredSeq: 0,
      updatedAt: now,
    };
    this.syntheticGroups.set(conversationId, synth);
    this.emitStateChange();
    return synth;
  }

  private async ensureSignedInForAction(actionLabel: string): Promise<boolean> {
    await this.ensureStarted();
    if (this.isConnected()) {
      return true;
    }
    const choice = await vscode.window.showInformationMessage(
      `CheeseIM: 执行“${actionLabel}”前请先登录并连接。`,
      "登录",
    );
    if (choice === "登录") {
      return this.signInInteractive();
    }
    return false;
  }

  async addFriendInteractive(): Promise<boolean> {
    if (!(await this.ensureSignedInForAction("添加好友"))) {
      return false;
    }
    const rawUserId = await vscode.window.showInputBox({
      title: "CheeseIM: 添加好友",
      prompt: "请输入对方的用户 ID 或手机号",
      placeHolder: "例如 13800000002",
      ignoreFocusOut: true,
      validateInput: (value) => {
        const trimmed = value.trim();
        if (!trimmed) {
          return "对方用户 ID 不能为空";
        }
        if (this.activeUserId && trimmed === this.activeUserId) {
          return "不能添加自己为好友";
        }
        return null;
      },
    });
    if (rawUserId === undefined) {
      return false;
    }
    const targetUserId = rawUserId.trim();
    const roster = await this.refreshRoster().catch(() => this.getRoster());
    if (roster.friends.some((f) => f.userId === targetUserId)) {
      void vscode.window.showInformationMessage(
        `CheeseIM: ${targetUserId} 已经是你的好友，可直接发起单聊。`,
      );
      return false;
    }
    const pendingIncoming = roster.incomingRequests.find(
      (r) =>
        r.fromUserId === targetUserId &&
        r.status === FriendRequestStatus.PENDING,
    );
    if (pendingIncoming) {
      const choice = await vscode.window.showInformationMessage(
        `CheeseIM: ${targetUserId} 已向你发送过好友申请，是否直接同意？`,
        "立即同意",
      );
      if (choice === "立即同意") {
        try {
          await this.acceptFriendRequest(targetUserId);
          void vscode.window.showInformationMessage(
            `CheeseIM: 已同意 ${targetUserId} 的好友申请。`,
          );
          return true;
        } catch (err) {
          void vscode.window.showErrorMessage(
            `CheeseIM: 同意好友申请失败 — ${err instanceof Error ? err.message : String(err)}`,
          );
        }
      }
      return false;
    }

    const defaultGreeting = this.activeDisplayName
      ? `你好，我是 ${this.activeDisplayName}`
      : "你好，请求添加你为好友";
    const rawMessage = await vscode.window.showInputBox({
      title: `CheeseIM: 向 ${targetUserId} 发送好友申请`,
      prompt: "验证附言（可选，直接回车跳过）",
      value: defaultGreeting,
      ignoreFocusOut: true,
    });
    if (rawMessage === undefined) {
      return false;
    }

    try {
      await this.sendFriendRequest(targetUserId, rawMessage);
      void vscode.window.showInformationMessage(
        `CheeseIM: 已向 ${targetUserId} 发送好友申请。`,
      );
      return true;
    } catch (err) {
      const isInvalidParam =
        err instanceof HttpApiError && (err.code === 1001 || err.status === 400);
      const detail = isInvalidParam
        ? "对方可能已是你的好友、已向你发送待处理申请，或用户 ID 无效（可切到「通讯录」查看）"
        : err instanceof Error
          ? err.message
          : String(err);
      void vscode.window.showErrorMessage(`CheeseIM: 发送好友申请失败 — ${detail}`);
      return false;
    }
  }

  async createGroupInteractive(): Promise<GroupDetailRecord | null> {
    if (!(await this.ensureSignedInForAction("创建群聊"))) {
      return null;
    }
    await this.refreshRoster().catch(() => {});

    const rawName = await vscode.window.showInputBox({
      title: "CheeseIM: 创建群聊（第 1 步）",
      prompt: "请输入群聊名称",
      placeHolder: "例如 后端研发群",
      ignoreFocusOut: true,
      validateInput: (value) => {
        const trimmed = value.trim();
        if (!trimmed) {
          return "群聊名称不能为空";
        }
        if (trimmed.length > 64) {
          return "群聊名称不能超过 64 个字符";
        }
        return null;
      },
    });
    if (rawName === undefined) {
      return null;
    }
    const groupName = rawName.trim();

    const selectedMemberIds: string[] = [];
    const friends = this.roster.friends.filter(
      (f) => f.userId && f.userId !== this.activeUserId,
    );

    if (friends.length > 0) {
      interface FriendPickItem extends vscode.QuickPickItem {
        userId: string;
      }
      const friendItems: FriendPickItem[] = friends.map((f) => ({
        label: f.displayName || f.userId,
        description: f.displayName && f.displayName !== f.userId ? f.userId : undefined,
        userId: f.userId,
      }));
      const picked = await vscode.window.showQuickPick<FriendPickItem>(friendItems, {
        title: `CheeseIM: 创建群聊「${groupName}」（第 2 步：选择好友成员）`,
        placeHolder: "可多选好友加入群聊，也可不选直接回车跳过",
        canPickMany: true,
        matchOnDescription: true,
        ignoreFocusOut: true,
      });
      if (picked === undefined) {
        return null;
      }
      for (const item of picked) {
        selectedMemberIds.push(item.userId);
      }
    }

    const extraPrompt =
      friends.length > 0
        ? "补充邀请其他成员 ID（可选，多个用英文逗号分隔，直接回车跳过）"
        : "当前暂无好友，可输入初始成员 ID（可选，多个用英文逗号分隔，直接回车创建仅含自己的群）";
    const rawExtra = await vscode.window.showInputBox({
      title: `CheeseIM: 创建群聊「${groupName}」（补充成员）`,
      prompt: extraPrompt,
      placeHolder: "例如 13800000002, 13800000003",
      ignoreFocusOut: true,
    });
    if (rawExtra === undefined) {
      return null;
    }

    const extraIds = rawExtra
      .split(/[,，\s]+/)
      .map((id: string) => id.trim())
      .filter(Boolean);
    const memberUserIds = Array.from(
      new Set([...selectedMemberIds, ...extraIds].filter((id) => id !== this.activeUserId)),
    );

    try {
      const created = await this.createGroup(groupName, memberUserIds);
      void vscode.window.showInformationMessage(
        `CheeseIM: 已创建群聊「${created.groupName || groupName}」。`,
      );
      return created;
    } catch (err) {
      void vscode.window.showErrorMessage(
        `CheeseIM: 创建群聊失败 — ${err instanceof Error ? err.message : String(err)}`,
      );
      return null;
    }
  }

  async manageFriendRequestsInteractive(): Promise<void> {
    if (!(await this.ensureSignedInForAction("处理好友申请"))) {
      return;
    }
    const roster = await this.refreshRoster().catch(() => this.getRoster());
    const pendingIncoming = roster.incomingRequests.filter(
      (r) => r.status === FriendRequestStatus.PENDING,
    );
    const pendingOutgoing = roster.outgoingRequests.filter(
      (r) => r.status === FriendRequestStatus.PENDING,
    );

    if (pendingIncoming.length === 0 && pendingOutgoing.length === 0) {
      void vscode.window.showInformationMessage("CheeseIM: 当前暂无待处理的好友申请。");
      return;
    }

    interface RequestPickItem extends vscode.QuickPickItem {
      direction: "incoming" | "outgoing";
      friendUserId: string;
    }
    const items: RequestPickItem[] = [
      ...pendingIncoming.map((r) => ({
        label: `收到申请 · ${r.fromUserId}`,
        description: "待处理",
        detail: r.requestMessage || "无附言",
        direction: "incoming" as const,
        friendUserId: r.fromUserId,
      })),
      ...pendingOutgoing.map((r) => ({
        label: `发出申请 · ${r.toUserId}`,
        description: "等待对方确认",
        detail: r.requestMessage || "无附言",
        direction: "outgoing" as const,
        friendUserId: r.toUserId,
      })),
    ];

    const selected = await vscode.window.showQuickPick(items, {
      title: "CheeseIM: 处理好友申请",
      placeHolder: "选择要处理的好友申请",
      matchOnDescription: true,
      matchOnDetail: true,
      ignoreFocusOut: true,
    });
    if (!selected) {
      return;
    }

    try {
      if (selected.direction === "incoming") {
        const action = await vscode.window.showQuickPick(
          [
            { label: "同意好友申请", action: "accept" as const },
            { label: "拒绝好友申请", action: "reject" as const },
          ],
          {
            title: `处理来自 ${selected.friendUserId} 的好友申请`,
            placeHolder: "选择操作",
            ignoreFocusOut: true,
          },
        );
        if (!action) return;
        if (action.action === "accept") {
          await this.acceptFriendRequest(selected.friendUserId);
          void vscode.window.showInformationMessage(
            `CheeseIM: 已同意 ${selected.friendUserId} 的好友申请。`,
          );
        } else {
          await this.rejectFriendRequest(selected.friendUserId);
          void vscode.window.showInformationMessage(
            `CheeseIM: 已拒绝 ${selected.friendUserId} 的好友申请。`,
          );
        }
      } else {
        const action = await vscode.window.showQuickPick(
          [{ label: "撤回此好友申请", action: "cancel" as const }],
          {
            title: `管理发给 ${selected.friendUserId} 的好友申请`,
            placeHolder: "选择操作",
            ignoreFocusOut: true,
          },
        );
        if (!action) return;
        await this.cancelFriendRequest(selected.friendUserId);
        void vscode.window.showInformationMessage(
          `CheeseIM: 已撤回发给 ${selected.friendUserId} 的好友申请。`,
        );
      }
    } catch (err) {
      void vscode.window.showErrorMessage(
        `CheeseIM: 处理好友申请失败 — ${err instanceof Error ? err.message : String(err)}`,
      );
    }
  }

  async startDirectChatInteractive(): Promise<{ conversationId: string; title: string } | null> {
    if (!(await this.ensureSignedInForAction("发起单聊"))) {
      return null;
    }
    const roster = await this.refreshRoster().catch(() => this.getRoster());

    interface DirectPickItem extends vscode.QuickPickItem {
      manual?: boolean;
      userId?: string;
      displayName?: string;
    }
    const items: DirectPickItem[] = [
      ...roster.friends.map((f) => ({
        label: f.displayName || f.userId,
        description: f.displayName && f.displayName !== f.userId ? f.userId : "好友",
        userId: f.userId,
        displayName: f.displayName || f.userId,
      })),
      {
        label: "$(person-add) 输入其他用户 ID / 手机号发起单聊…",
        description: "直接输入对方 ID",
        manual: true,
      },
    ];

    const picked = await vscode.window.showQuickPick(items, {
      title: "CheeseIM: 发起单聊",
      placeHolder: "选择好友或输入对方用户 ID",
      matchOnDescription: true,
      ignoreFocusOut: true,
    });
    if (!picked) {
      return null;
    }

    let targetUserId = picked.userId;
    let title = picked.displayName;

    if (picked.manual || !targetUserId) {
      const rawId = await vscode.window.showInputBox({
        title: "CheeseIM: 输入单聊对象",
        prompt: "请输入对方的用户 ID 或手机号",
        placeHolder: "例如 13800000002",
        ignoreFocusOut: true,
        validateInput: (value) => {
          const trimmed = value.trim();
          if (!trimmed) return "对方用户 ID 不能为空";
          if (this.activeUserId && trimmed === this.activeUserId) {
            return "不能与自己发起单聊";
          }
          return null;
        },
      });
      if (rawId === undefined) {
        return null;
      }
      targetUserId = rawId.trim();
      title = targetUserId;
    }

    const ensured = this.ensureDirectConversation(targetUserId, title);
    if (!ensured) {
      return null;
    }
    return { conversationId: ensured.conversationId, title: ensured.title };
  }

  setActiveReadConversation(conversationId: string): void {
    this.activeReadConvId = conversationId;
  }

  private requireConnectedHttp(): {
    engine: CheeseSyncEngine;
    token: string;
  } {
    if (!this.isConnected() || !this.engine || !this.activeToken) {
      throw new Error("当前未连接到服务端");
    }
    return { engine: this.engine, token: this.activeToken };
  }

  async revokeMessage(conversationId: string, serverMsgId: string): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    const target = this.getMessages(conversationId).find(m => m.serverMsgId === serverMsgId);
    if (!target || target.revoked || target.senderId !== this.activeUserId) {
      throw new Error("只能撤回当前会话中自己发送的有效消息");
    }
    await engine.http.revokeMessageHttp(token, conversationId, serverMsgId);
    if (engine === this.engine) await engine.syncConversationMutations(conversationId);
  }

  private async resolveAvatar(ref: string): Promise<void> {
    if (this.avatar?.ref === ref) return this.avatar.pending;
    const avatar: NonNullable<typeof this.avatar> = { ref };
    this.avatar = avatar;
    if (!ref.startsWith("media:")) return;
    avatar.pending = this.fetchAttachmentBytes(ref.slice(6), "original", MAX_AVATAR_BYTES)
      .then(({ bytes, mimeType }) => {
        if (this.avatar === avatar && /^image\/(png|jpeg|gif|webp)$/i.test(mimeType)) {
          avatar.dataUrl = `data:${mimeType};base64,${Buffer.from(bytes).toString("base64")}`;
          this.emitStateChange();
        }
      })
      .catch(() => {
        if (this.avatar === avatar) this.avatar = undefined;
      });
    return avatar.pending;
  }

  getAvatarDataUrl(): string | undefined {
    return this.authConfirmed ? this.avatar?.dataUrl : undefined;
  }

  getCachedAvatarRef(avatarRef: string): string | undefined {
    if (!this.authConfirmed) return undefined;
    const key = avatarRef.trim();
    if (!key) return undefined;
    if (this.avatar?.ref === key && this.avatar.dataUrl) {
      return this.avatar.dataUrl;
    }
    return this.mediaAvatarCache.get(key);
  }

  async resolveAvatarRef(avatarRef: string): Promise<string | undefined> {
    if (!this.authConfirmed) return undefined;
    const key = avatarRef.trim();
    if (!key.startsWith("media:")) return undefined;
    const cached = this.getCachedAvatarRef(key);
    if (cached) return cached;
    const inFlight = this.mediaAvatarPending.get(key);
    if (inFlight) return inFlight;

    const originEpoch = this.epoch;
    const task = this.fetchAttachmentBytes(key.slice(6), "original", MAX_AVATAR_BYTES)
      .then(({ bytes, mimeType }) => {
        if (this.epoch !== originEpoch || !this.authConfirmed) return undefined;
        if (!/^image\/(png|jpeg|gif|webp)$/i.test(mimeType)) return undefined;
        const dataUrl = `data:${mimeType};base64,${Buffer.from(bytes).toString("base64")}`;
        if (this.mediaAvatarCache.size >= 100) {
          const oldest = this.mediaAvatarCache.keys().next().value;
          if (oldest !== undefined) this.mediaAvatarCache.delete(oldest);
        }
        this.mediaAvatarCache.set(key, dataUrl);
        return dataUrl;
      })
      .catch(() => undefined)
      .finally(() => {
        this.mediaAvatarPending.delete(key);
      });
    this.mediaAvatarPending.set(key, task);
    return task;
  }

  async getMyProfile() {
    const { engine, token } = this.requireConnectedHttp();
    const profile = await engine.http.getMyProfile(token);
    if (engine === this.engine) await this.resolveAvatar(profile.avatarUrl);
    return profile;
  }

  async updateMyProfile(patch: { nickname?: string; avatarUrl?: string }) {
    const { engine, token } = this.requireConnectedHttp();
    const profile = await engine.http.updateMyProfile(token, patch);
    if (engine === this.engine) {
      void this.resolveAvatar(profile.avatarUrl);
      engine.updateSelfProfile(profile.nickname, profile.avatarUrl);
      this.activeDisplayName = profile.nickname || this.activeUserId;
      this.emitStateChange();
    }
    return profile;
  }

  async uploadAvatarFile(filePath: string) {
    const { engine, token } = this.requireConnectedHttp();
    const mimeType = inferMimeFromFileName(filePath);
    const stat = await fs.stat(filePath);
    if (!stat.isFile() || stat.size < 1 || stat.size > MAX_AVATAR_BYTES ||
        !/^image\/(png|jpeg|gif|webp)$/.test(mimeType)) {
      throw new Error("请选择 5 MB 以内的 PNG、JPEG、GIF 或 WebP 图片");
    }
    const bytes = await fs.readFile(filePath);
    if (bytes.length > MAX_AVATAR_BYTES) throw new Error("头像超过 5 MB");
    const file = Object.assign(new Blob([bytes], { type: mimeType }), { name: path.basename(filePath) });
    const completed = await engine.http.uploadMediaFile(token, file, "AVATAR");
    if (!completed.media?.mediaId) throw new Error("头像上传未返回媒体标识");
    return { avatarUrl: `media:${completed.media.mediaId}` };
  }

  async getUserSettings() {
    const { engine, token } = this.requireConnectedHttp();
    return engine.http.getUserSettings(token);
  }

  async updateUserSettings(receiveOpt: number): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    await engine.http.updateUserSettings(token, receiveOpt);
  }

  async listOnlineDevices() {
    const { engine, token } = this.requireConnectedHttp();
    return engine.http.listOnlineDevices(token);
  }

  async listMyBots(): Promise<UserBotRecord[]> {
    const { engine, token } = this.requireConnectedHttp();
    return engine.http.listMyBots(token);
  }

  async createMyBot(payload: {
    displayName: string;
    iconPreset?: string;
    ttlSeconds?: number;
  }): Promise<UserBotRecord> {
    const { engine, token } = this.requireConnectedHttp();
    return engine.http.createMyBot(token, payload);
  }

  async updateMyBot(
    botUserId: string,
    patch: { displayName?: string; iconPreset?: string; status?: "active" | "paused" },
  ): Promise<UserBotRecord> {
    const { engine, token } = this.requireConnectedHttp();
    return engine.http.updateMyBot(token, botUserId, patch);
  }

  async rotateMyBotToken(botUserId: string, ttlSeconds?: number): Promise<UserBotRecord> {
    const { engine, token } = this.requireConnectedHttp();
    return engine.http.rotateMyBotToken(token, botUserId, ttlSeconds);
  }

  async deleteMyBot(botUserId: string): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    await engine.http.deleteMyBot(token, botUserId);
  }

  async kickoffDevice(deviceId: string): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    const current = engine.getDiagnostics().deviceId === deviceId;
    await engine.http.kickoffDevice(token, deviceId);
    if (current && engine === this.engine) {
      await this.resetSessionState("signed_out", undefined, false, true);
    }
  }

  async kickoffAllDevices(): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    await engine.http.kickoffAll(token, engine.getDiagnostics().userId);
    if (engine === this.engine) {
      await this.resetSessionState("signed_out", undefined, false, true);
    }
  }

  getDiagnostics() {
    return this.getEngine()?.getDiagnostics() ?? null;
  }

  async updateConversationSettings(
    conversationId: string,
    patch: { pinned?: boolean; recvMsgOpt?: 0 | 1 | 2 },
  ): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    const conv = this.getConversations().find(
      (c) => c.conversationId === conversationId,
    );
    const isGroup = conversationId.startsWith("g:");
    const conversationType = conv?.conversationType ?? (isGroup ? 2 : 1);
    const targetId =
      conv?.targetId ??
      (isGroup
        ? conversationId.slice(2)
        : conversationId
            .slice(2)
            .split(":")
            .find((part) => part && part !== this.activeUserId) ?? "");
    await engine.http.setConversationSettings(token, {
      conversationId,
      conversationType,
      targetId,
      pinned: patch.pinned,
      recvMsgOpt: patch.recvMsgOpt,
    });
    if (conv) {
      if (patch.pinned !== undefined) {
        conv.pinned = patch.pinned;
      }
      if (patch.recvMsgOpt !== undefined) {
        conv.receiveOpt = patch.recvMsgOpt;
      }
    }
    const synthGroup = this.syntheticGroups.get(conversationId);
    if (synthGroup) {
      this.syntheticGroups.set(conversationId, {
        ...synthGroup,
        ...(patch.pinned !== undefined ? { pinned: patch.pinned } : {}),
        ...(patch.recvMsgOpt !== undefined ? { receiveOpt: patch.recvMsgOpt } : {}),
      });
    }
    const synthDirect = this.syntheticDirects.get(conversationId);
    if (synthDirect) {
      this.syntheticDirects.set(conversationId, {
        ...synthDirect,
        ...(patch.pinned !== undefined ? { pinned: patch.pinned } : {}),
        ...(patch.recvMsgOpt !== undefined ? { receiveOpt: patch.recvMsgOpt } : {}),
      });
    }
    if (typeof engine.bootstrapHttp === "function") {
      await engine.bootstrapHttp().catch(() => {});
    }
    this.emitStateChange();
  }

  async deleteConversation(conversationId: string): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    await engine.http.deleteConversation(token, conversationId);
    this.syntheticGroups.delete(conversationId);
    this.syntheticDirects.delete(conversationId);
    if (typeof engine.bootstrapHttp === "function") {
      await engine.bootstrapHttp().catch(() => {});
    }
    this.emitStateChange();
  }

  async getGroupDetail(groupId: string): Promise<GroupDetailRecord> {
    const { engine, token } = this.requireConnectedHttp();
    return engine.http.getGroupDetail(token, groupId);
  }

  async listGroupMembers(groupId: string): Promise<GroupMemberRecord[]> {
    const { engine, token } = this.requireConnectedHttp();
    return engine.http.listGroupMembers(token, groupId);
  }

  async updateGroupInfo(
    groupId: string,
    patch: { groupName?: string; notification?: string; introduction?: string },
  ): Promise<GroupDetailRecord> {
    const { engine, token } = this.requireConnectedHttp();
    const updated = await engine.http.updateGroupInfo(token, groupId, patch);
    await this.refreshRoster().catch(() => {});
    this.emitStateChange();
    return updated;
  }

  async inviteGroupMembers(groupId: string, userIds: string[]): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    await engine.http.inviteGroupMembers(token, groupId, userIds);
    this.emitStateChange();
  }

  async removeGroupMembers(groupId: string, userIds: string[]): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    await engine.http.removeGroupMembers(token, groupId, userIds);
    this.emitStateChange();
  }

  async updateGroupMemberRole(
    groupId: string,
    userId: string,
    roleLevel: number,
  ): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    await engine.http.updateGroupMemberRole(token, groupId, userId, roleLevel);
    this.emitStateChange();
  }

  async muteGroupMember(
    groupId: string,
    userId: string,
    muteSeconds: number,
  ): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    await engine.http.muteGroupMember(token, groupId, userId, muteSeconds);
    this.emitStateChange();
  }

  async updateMyGroupNickname(groupId: string, nickname: string): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    await engine.http.updateMyGroupNickname(token, groupId, nickname);
    this.emitStateChange();
  }

  async updateGroupMemberNickname(
    groupId: string,
    userId: string,
    nickname: string,
  ): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    await engine.http.updateGroupMemberNickname(token, groupId, userId, nickname);
    this.emitStateChange();
  }

  async leaveGroup(groupId: string): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    await engine.http.leaveGroup(token, groupId);
    this.syntheticGroups.delete(buildGroupConversationId(groupId));
    await this.refreshRoster().catch(() => {});
    if (typeof engine.bootstrapHttp === "function") {
      await engine.bootstrapHttp().catch(() => {});
    }
    this.emitStateChange();
  }

  async dismissGroup(groupId: string): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    await engine.http.dismissGroup(token, groupId);
    this.syntheticGroups.delete(buildGroupConversationId(groupId));
    this.emitGroupDismissed(groupId);
    await this.refreshRoster().catch(() => {});
    if (typeof engine.bootstrapHttp === "function") {
      await engine.bootstrapHttp().catch(() => {});
    }
    this.emitStateChange();
  }

  async listBlacklist(): Promise<string[]> {
    const { engine, token } = this.requireConnectedHttp();
    return engine.http.listBlacklist(token);
  }

  async blockUser(targetUserId: string): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    await engine.http.blockUser(token, targetUserId);
    this.emitStateChange();
  }

  async unblockUser(targetUserId: string): Promise<void> {
    const { engine, token } = this.requireConnectedHttp();
    await engine.http.unblockUser(token, targetUserId);
    this.emitStateChange();
  }

  async markReadUpTo(conversationId: string, renderedMaxSeq: number): Promise<void> {
    if (!this.isConnected() || !this.engine) {
      return;
    }
    if (this.activeReadConvId !== conversationId) {
      return;
    }
    if (renderedMaxSeq <= 0) {
      return;
    }
    const conv = this.getConversations().find((c) => c.conversationId === conversationId);
    const sdkMaxSeq = Math.max(
      conv?.maxSeq ?? 0,
      maxPositiveSeq(this.engine.getMessages(conversationId)),
    );
    if (renderedMaxSeq < sdkMaxSeq) {
      // Rendered view lags behind latest known messages; sync first before marking read.
      await this.engine.pullLatestMessages(conversationId);
      this.emitMessagesChange(conversationId);
      return;
    }
    const prevMarked = this.lastMarkedReadSeq.get(conversationId) ?? 0;
    if (renderedMaxSeq <= prevMarked) {
      return;
    }
    this.lastMarkedReadSeq.set(conversationId, renderedMaxSeq);
    try {
      await this.engine.markConversationRead(conversationId);
      this.emitStateChange();
    } catch {
      this.log("session.markReadFailed");
    }
  }

  onStateChange(listener: () => void): vscode.Disposable {
    this.stateListeners.add(listener);
    return new vscode.Disposable(() => {
      this.stateListeners.delete(listener);
    });
  }

  onRosterChange(listener: () => void): vscode.Disposable {
    this.rosterListeners.add(listener);
    return new vscode.Disposable(() => {
      this.rosterListeners.delete(listener);
    });
  }

  onMessagesChange(listener: (conversationId: string) => void): vscode.Disposable {
    this.messageListeners.add(listener);
    return new vscode.Disposable(() => {
      this.messageListeners.delete(listener);
    });
  }

  onGroupDismissed(listener: (groupId: string, groupName?: string) => void): vscode.Disposable {
    this.groupDismissedListeners.add(listener);
    return new vscode.Disposable(() => {
      this.groupDismissedListeners.delete(listener);
    });
  }

  async dispose(): Promise<void> {
    if (this.disposed) return;
    this.disposed = true;
    const prevEngine = this.engine;
    this.epoch += 1;
    this.engine = null;
    this.avatar = undefined;
    this.mediaAvatarCache.clear();
    this.mediaAvatarPending.clear();
    this.authConfirmed = false;
    this.activeReadConvId = "";
    this.startupPromise = null;

    for (const d of this.disposables) {
      d.dispose();
    }
    this.disposables.length = 0;

    this.stateListeners.clear();
    this.rosterListeners.clear();
    this.messageListeners.clear();
    this.groupDismissedListeners.clear();

    if (prevEngine) {
      // Keep SecretStorage intact for next activation.
      await prevEngine.stop(false).catch(() => {});
    }
  }
}
