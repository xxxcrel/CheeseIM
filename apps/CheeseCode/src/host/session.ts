import { randomBytes } from "node:crypto";
import * as vscode from "vscode";
import {
  CheeseHttpClient,
  CheeseSyncEngine,
  HttpApiError,
  MemoryUserCacheStore,
  PlatformType,
  decodeImTokenClaims,
  isNotificationConversation,
  type CheeseSyncEngineOptions,
  type ConnectionStatus,
  type ConversationRecord,
  type GroupRecord,
  type MessageRecord,
  type SessionState,
  type SyncEngineListener,
} from "@cheeseim/sdk";
import type { ConnectionPhase } from "../shared/events";
import type { AuthAccountSnapshot, EndpointPair, SessionService } from "./contracts";

const ACTIVE_ACCOUNT_REF_KEY = "cheeseim.activeAccountRef";
const TOKEN_SECRET_PREFIX = "cheeseim.token::";
const DEVICE_ID_KEY = "cheeseim.deviceId.v1";
const LAST_PHONE_KEY = "cheeseim.lastPhone.v1";
export const DEFAULT_DEV_SERVER_API_SECRET =
  "cheeseim-dev-server-secret-change-in-production-32bytes";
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

export class SessionController implements SessionService {
  private readonly context: vscode.ExtensionContext;
  private readonly options: SessionControllerOptions;
  private readonly stateListeners = new Set<() => void>();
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
  private activeToken: string | null = null;
  private engine: CheeseSyncEngine | null = null;
  private authConfirmed = false;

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
      onProfileUpdated: (nickname) => {
        if (originEpoch !== this.epoch) return;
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

    const engineOptions: CheeseSyncEngineOptions = {
      cacheStore: new MemoryUserCacheStore(),
      autoDeliveryAck: false,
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
    const devServerApiSecret =
      config.get<string>("devServerApiSecret")?.trim() || DEFAULT_DEV_SERVER_API_SECRET;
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
    this.authConfirmed = false;
    this.activeReadConvId = "";
    this.startupPromise = null;
    this.startupEpoch = -1;
    this.lastMarkedReadSeq.clear();
    this.loadOlderInFlight.clear();
    this.catchUpInFlight.clear();
    this.trackedConversations.clear();
    this.syntheticGroups.clear();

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

  async sendText(conversationId: string, text: string): Promise<MessageRecord> {
    if (!this.isConnected() || !this.engine) {
      throw new Error("当前未连接到服务端，无法发送消息");
    }
    const originEpoch = this.epoch;
    this.trackedConversations.add(conversationId);
    const sent = await this.engine.sendTextMessage(conversationId, text);
    if (originEpoch === this.epoch) {
      // Do not clobber newer snapshots from SDK listeners; just trigger refresh.
      this.emitMessagesChange(conversationId);
      this.emitStateChange();
    }
    return sent;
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

  ensureGroupConversation(groupId: string, groupName: string): ConversationRecord | null {
    if (!this.authConfirmed || !this.engine) {
      return null;
    }
    const trimmedId = groupId.trim();
    if (!trimmedId) {
      return null;
    }
    const conversationId = trimmedId.startsWith("g:") ? trimmedId : `g:${trimmedId}`;
    const rawGroupId = conversationId.slice(2);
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

  setActiveReadConversation(conversationId: string): void {
    this.activeReadConvId = conversationId;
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
    this.authConfirmed = false;
    this.activeReadConvId = "";
    this.startupPromise = null;

    for (const d of this.disposables) {
      d.dispose();
    }
    this.disposables.length = 0;

    this.stateListeners.clear();
    this.messageListeners.clear();
    this.groupDismissedListeners.clear();

    if (prevEngine) {
      // Keep SecretStorage intact for next activation.
      await prevEngine.stop(false).catch(() => {});
    }
  }
}
