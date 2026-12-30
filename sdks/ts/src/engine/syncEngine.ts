import { CheeseHttpClient, HttpApiError } from "../protocol/httpClient.js";
import type {
  ProtoChatDeliveryNotifyPayload,
  ProtoChatReadNotifyPayload,
  ProtoChatRevokeNotifyPayload,
  ProtoChatSendAckPayload,
  ProtoChatTypingNotifyPayload,
  ProtoForceLogoutNotifyPayload,
  ProtoMessagePayload,
} from "../protocol/protoCodec.js";
import { CheeseWsClient, WsCommandError } from "../protocol/wsClient.js";
import {
  ChatType,
  ContentType,
  ControlEventType,
  ErrorAction,
  type ErrorActionName,
  ErrorCode,
  MessageStatus,
  PlatformType,
  TypingAction,
  type AttachmentPayload,
  type ConnectionStatus,
  type ControlEventRecord,
  type ConversationRecord,
  type ConversationSyncCursor,
  type DiagnosticsSnapshot,
  type EndpointConfig,
  type FetchLike,
  type ImageDimensionsReader,
  type MediaTypeName,
  type MediaUploadInput,
  type MediaVariantName,
  type MessageMutationSyncCursor,
  type MessageRecord,
  type MessageSendRejectedPayload,
  type RevokeTombstone,
  type RosterSnapshot,
  type SessionState,
  type TypingState,
  type WebSocketLikeConstructor,
} from "../types/im.js";
import {
  buildGroupConversationId,
  deriveConversationIdFromMessage,
  deriveTargetFromConversationId,
  isCanonicalDirectConversationId,
  isNotificationConversation,
  isNotificationMessage,
  isRawNotificationJson,
} from "../utils/conversation.js";
import { decodeUtf8, encodeUtf8, generateId } from "../utils/encoding.js";
import { formatMediaPreview, inferMediaTypeFromFile } from "../utils/media.js";
import { IndexedDBUserCacheStore, type UserCacheStoreLike } from "./cache.js";

const PAGE_SIZE = 40;
const MAX_MESSAGES_PER_CONV = 200;

export interface SyncEngineListener {
  onConversationsChanged?: (conversations: ConversationRecord[]) => void;
  onMessagesChanged?: (conversationId: string, messages: MessageRecord[]) => void;
  onRosterChanged?: (roster: RosterSnapshot) => void;
  onBlacklistChanged?: (blacklist: string[]) => void;
  onUserReceiveOptChanged?: (receiveOpt: number) => void;
  onConnectionChanged?: (state: ConnectionStatus, attempts: number) => void;
  onTypingChanged?: (conversationId: string, typing: TypingState | null) => void;
  onIncomingMessage?: (conversationId: string, message: MessageRecord) => void;
  onMessageSendRejected?: (payload: MessageSendRejectedPayload) => void;
  onGroupDismissed?: (groupId: string, groupName?: string) => void;
  onForceLogout?: (reason: string) => void;
  /** 凭证恢复并更新会话 token 后回调，供上层同步持久化新会话。 */
  onSessionRefreshed?: (session: SessionState) => void;
  onProfileUpdated?: (nickname: string, avatarUrl?: string) => void;
  onUserAvatarsChanged?: (avatars: Record<string, string>) => void;
  onError?: (message: string) => void;
  onCommandError?: (err: WsCommandError) => void;
  onLatencyChanged?: (latencyMs: number) => void;
  /** 判断目标会话当前是否正处于用户可见且聚焦的聊天界面中，用于决定是否自动发送已读回执 */
  isConversationActivelyViewed?: (conversationId: string) => boolean;
}

/**
 * 合并并排序会话列表：置顶优先，其次按最新消息时间降序。
 */
export function sortConversations(list: ConversationRecord[]): ConversationRecord[] {
  return [...list].sort((a, b) => {
    if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
    const tDiff = (b.lastMessageTime || b.updatedAt || 0) - (a.lastMessageTime || a.updatedAt || 0);
    if (tDiff !== 0) return tDiff;
    return a.conversationId.localeCompare(b.conversationId);
  });
}

function deliveryStateRank(state?: MessageRecord["deliveryState"]): number {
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

function clientIdentityKey(senderId: string | undefined, clientMsgId: string | undefined): string {
  if (!clientMsgId) return "";
  return `${senderId ?? ""}\u0000${clientMsgId}`;
}

/**
 * 合并并去重同一会话的消息列表：优先按 serverMsgId，其次按 (senderId, clientMsgId) 合并，按 seq 升序排列。
 */
export function mergeConversationMessages(
  existing: MessageRecord[],
  incoming: MessageRecord[],
  selfUserId: string,
  peerDeliveredSeq: number,
  peerReadSeq: number,
): MessageRecord[] {
  const byKey = new Map<string, MessageRecord>();
  const clientIndex = new Map<string, string>();
  const serverIndex = new Map<string, string>();

  const canMergeWithExisting = (candidate: MessageRecord | undefined, incomingMsg: MessageRecord): boolean => {
    if (!candidate) return false;
    if (incomingMsg.serverMsgId && candidate.serverMsgId && incomingMsg.serverMsgId !== candidate.serverMsgId) {
      return false;
    }
    if (incomingMsg.senderId && candidate.senderId && incomingMsg.senderId !== candidate.senderId) {
      return false;
    }
    return true;
  };

  const upsert = (msg: MessageRecord) => {
    let key: string | undefined;
    if (msg.serverMsgId && serverIndex.has(msg.serverMsgId)) {
      key = serverIndex.get(msg.serverMsgId);
    } else {
      const ck = clientIdentityKey(msg.senderId, msg.clientMsgId);
      if (ck && clientIndex.has(ck)) {
        const candidateKey = clientIndex.get(ck);
        if (candidateKey && canMergeWithExisting(byKey.get(candidateKey), msg)) {
          key = candidateKey;
        }
      }
      if (!key && byKey.has(msg.localId) && canMergeWithExisting(byKey.get(msg.localId), msg)) {
        key = msg.localId;
      }
    }

    const prev = key ? byKey.get(key) : undefined;
    const incomingAuthoritative = msg.seq > 0;
    const prevAuthoritative = Boolean(prev && prev.seq > 0);
    const preferPrevPayload = Boolean(prevAuthoritative && !incomingAuthoritative);
    const finalRevoked = Boolean(msg.revoked || prev?.revoked);

    const merged: MessageRecord = prev
      ? {
          ...prev,
          ...msg,
          localId: prev.localId,
          seq: incomingAuthoritative ? msg.seq : prev.seq,
          serverMsgId: incomingAuthoritative
            ? msg.serverMsgId || prev.serverMsgId
            : prevAuthoritative
              ? prev.serverMsgId || msg.serverMsgId
              : msg.serverMsgId || prev.serverMsgId,
          clientMsgId: msg.clientMsgId || prev.clientMsgId,
          contentType: preferPrevPayload
            ? prev.contentType || msg.contentType
            : msg.contentType || prev.contentType,
          sendTime: preferPrevPayload
            ? prev.sendTime || msg.sendTime
            : incomingAuthoritative
              ? msg.sendTime || prev.sendTime
              : msg.sendTime || prev.sendTime,
          createTime: preferPrevPayload
            ? prev.createTime || msg.createTime
            : incomingAuthoritative
              ? msg.createTime || prev.createTime
              : msg.createTime || prev.createTime,
          status: preferPrevPayload ? prev.status : msg.status,
          deliveryState:
            msg.deliveryState === "failed"
              ? prev.seq > 0 || deliveryStateRank(prev.deliveryState) >= deliveryStateRank("committed")
                ? prev.deliveryState
                : "failed"
              : deliveryStateRank(msg.deliveryState) >= deliveryStateRank(prev.deliveryState)
                ? msg.deliveryState
                : prev.deliveryState,
          text: finalRevoked
            ? ""
            : incomingAuthoritative
              ? msg.text
              : prevAuthoritative
                ? prev.text
                : msg.text || prev.text,
          revoked: finalRevoked,
          revokeOperatorUserId: msg.revokeOperatorUserId || prev.revokeOperatorUserId,
          revokeOperatorName: msg.revokeOperatorName || prev.revokeOperatorName,
          revokedAt: msg.revokedAt || prev.revokedAt,
          replyToMsgId: preferPrevPayload
            ? prev.replyToMsgId || msg.replyToMsgId
            : msg.replyToMsgId || prev.replyToMsgId,
          replyToPreview: preferPrevPayload
            ? prev.replyToPreview || msg.replyToPreview
            : msg.replyToPreview || prev.replyToPreview,
          attributes: preferPrevPayload
            ? prev.attributes ?? msg.attributes
            : incomingAuthoritative
              ? msg.attributes ?? prev.attributes
              : msg.attributes ?? prev.attributes,
        }
      : {
          ...msg,
          localId:
            byKey.has(msg.localId) && !canMergeWithExisting(byKey.get(msg.localId), msg)
              ? `${msg.senderId || "msg"}:${msg.serverMsgId || msg.clientMsgId || msg.localId}`
              : msg.localId,
        };

    // 根据服务端已定序 seq 与对端高水位派生发送方消息状态
    if (merged.senderId === selfUserId && merged.seq > 0 && merged.deliveryState !== "failed") {
      if (peerReadSeq >= merged.seq) {
        merged.deliveryState = "read";
      } else if (peerDeliveredSeq >= merged.seq) {
        merged.deliveryState = "delivered";
      } else if (
        merged.deliveryState === "sent" ||
        deliveryStateRank(merged.deliveryState) < deliveryStateRank("committed")
      ) {
        merged.deliveryState = "committed";
      }
    }

    const finalKey = merged.localId;
    byKey.set(finalKey, merged);
    const mergedClientKey = clientIdentityKey(merged.senderId, merged.clientMsgId);
    if (mergedClientKey) clientIndex.set(mergedClientKey, finalKey);
    if (merged.serverMsgId) serverIndex.set(merged.serverMsgId, finalKey);
  };

  for (const m of existing) upsert(m);
  for (const m of incoming) upsert(m);

  const sorted = Array.from(byKey.values()).sort((a, b) => {
    if (a.seq > 0 && b.seq > 0 && a.seq !== b.seq) return a.seq - b.seq;
    if (a.sendTime !== b.sendTime) return a.sendTime - b.sendTime;
    if (a.seq > 0 && b.seq <= 0) return -1;
    if (a.seq <= 0 && b.seq > 0) return 1;
    return a.localId.localeCompare(b.localId);
  });

  return sorted.slice(-MAX_MESSAGES_PER_CONV);
}

export interface AuthRefreshResult {
  token: string;
  sessionId?: string;
  expireAt?: number;
}

export interface CheeseSyncEngineOptions {
  /** 可选本地缓存实现；默认浏览器使用 IndexedDB，Node.js 自动降级为内存缓存。 */
  cacheStore?: UserCacheStoreLike;
  /** 可选自定义 fetch 实现。 */
  fetch?: FetchLike;
  /** 可选自定义 WebSocket 构造器（兼容旧版 Node.js + ws 库或单测）。 */
  webSocket?: WebSocketLikeConstructor;
  /** 可选图片尺寸探测函数（浏览器端可传入基于 Image/URL.createObjectURL 的读取器）。 */
  readImageDimensions?: ImageDimensionsReader;
  /** 发送遇到 BACKOFF 类错误时的最大幂等重试次数（默认 2 次）。 */
  sendBackoffMaxRetries?: number;
  /** 发送遇到 BACKOFF 类错误时的基础退避毫秒数（默认 150ms）。 */
  sendBackoffBaseDelayMs?: number;
  /** 可选凭证恢复回调；收到 REAUTHENTICATE (1003) 时由引擎合并并发调用以刷新凭证并重连。 */
  refreshAuth?: (
    session: SessionState,
    err: WsCommandError | HttpApiError,
  ) => Promise<string | AuthRefreshResult | null | undefined>;
}

/**
 * CheeseIM 同步与状态协调引擎。
 * 统一驱动 HTTP 控制面拉取、WebSocket 实时推送、已读/送达水位推进与本地缓存持久化。
 */
export class CheeseSyncEngine {
  readonly http: CheeseHttpClient;
  readonly ws: CheeseWsClient;
  private readonly cache: UserCacheStoreLike;
  private readonly listener: SyncEngineListener;
  private readonly readImageDimensions?: ImageDimensionsReader;
  private readonly sendBackoffMaxRetries: number;
  private readonly sendBackoffBaseDelayMs: number;
  private readonly refreshAuth?: CheeseSyncEngineOptions["refreshAuth"];

  private session: SessionState | null = null;
  private sessionEpoch = 0;
  private pendingBackoffCancellers = new Set<() => void>();
  /** 仅保存在当前登录会话内存中的待重试发送参数（含 attachmentToken），禁止写入本地持久化聊天记录。 */
  private pendingRetrySendParams = new Map<string, ProtoMessagePayload>();
  private reauthPromise: Promise<boolean> | null = null;
  private reauthAttemptedWithoutSuccess = false;
  private httpReauthBlockedForToken: string | null = null;
  private endpoints: EndpointConfig;
  private conversations = new Map<string, ConversationRecord>();
  private messagesByConv = new Map<string, MessageRecord[]>();
  private conversationCursor: ConversationSyncCursor = { versionId: "", version: 0, idHash: 0 };
  private controlEventCursor = 0;
  private mutationCursors = new Map<string, MessageMutationSyncCursor>();
  private revokeTombstones = new Map<string, RevokeTombstone>();
  private coveredRangesByConv = new Map<string, Array<{ beginSeq: number; endSeq: number }>>();
  private roster: RosterSnapshot = {
    friends: [],
    incomingRequests: [],
    outgoingRequests: [],
    groups: [],
  };
  private blacklist: string[] = [];
  private userReceiveOpt = 0;
  private userNicknames = new Map<string, string>();
  private userAvatars = new Map<string, string>();
  private mediaUrlCache = new Map<string, { url: string; expiresAtMs: number }>();
  private pendingProfileIds = new Set<string>();
  private latencyMs: number | null = null;
  private lastSyncAt: number | null = null;
  private persistTimer: ReturnType<typeof setTimeout> | null = null;
  private activeConversationId = "";

  constructor(
    endpoints: EndpointConfig,
    listener: SyncEngineListener = {},
    options: CheeseSyncEngineOptions = {},
  ) {
    this.endpoints = endpoints;
    this.listener = listener;
    this.cache = options.cacheStore ?? new IndexedDBUserCacheStore();
    this.readImageDimensions = options.readImageDimensions;
    this.sendBackoffMaxRetries = Math.max(0, options.sendBackoffMaxRetries ?? 2);
    this.sendBackoffBaseDelayMs = Math.max(0, options.sendBackoffBaseDelayMs ?? 150);
    this.refreshAuth = options.refreshAuth;
    this.http = new CheeseHttpClient(endpoints.apiBaseUrl, { fetch: options.fetch });
    this.ws = new CheeseWsClient(
      {
        onStateChange: (state, attempts) => this.listener.onConnectionChanged?.(state, attempts),
        onAuthenticated: () => {
          this.reauthAttemptedWithoutSuccess = false;
          void this.syncAfterConnected();
        },
        onChatMessage: (msg) => this.handleIncomingWsMessage(msg),
        onChatSendAck: (ack) => this.handleSendAck(ack),
        onChatReadNotify: (notify) => this.handleReadNotify(notify),
        onChatRevokeNotify: (notify) => this.handleRevokeNotify(notify),
        onChatTypingNotify: (notify) => this.handleTypingNotify(notify),
        onChatDeliveryNotify: (notify) => this.handleDeliveryNotify(notify),
        onForceLogout: (notify) => this.handleForceLogout(notify),
        onReauthenticate: (err) => {
          void this.handleReauthenticate(err);
        },
        onAuthRejected: (err) => {
          this.triggerForceLogout(err.message || "账号认证被拒绝，请重新登录");
        },
        onError: (err) => {
          this.listener.onCommandError?.(err);
          this.listener.onError?.(err.message || `Protocol error (${err.code})`);
          if (err.action === ErrorAction.REAUTHENTICATE && this.ws.getState() === "connected") {
            void this.handleReauthenticate(err);
          }
        },
        onLatency: (ms) => {
          this.latencyMs = ms;
          this.listener.onLatencyChanged?.(ms);
        },
      },
      { webSocket: options.webSocket },
    );
  }

  updateEndpoints(endpoints: EndpointConfig): void {
    this.endpoints = endpoints;
    this.http.setBaseUrl(endpoints.apiBaseUrl);
  }

  setActiveConversation(conversationId: string): void {
    this.activeConversationId = conversationId;
  }

  getConversations(): ConversationRecord[] {
    return sortConversations(Array.from(this.conversations.values()));
  }

  getMessages(conversationId: string): MessageRecord[] {
    return this.messagesByConv.get(conversationId) ?? [];
  }

  getAllCachedMessages(): Record<string, MessageRecord[]> {
    const out: Record<string, MessageRecord[]> = {};
    for (const [k, v] of this.messagesByConv.entries()) {
      out[k] = v;
    }
    return out;
  }

  getDiagnostics(): DiagnosticsSnapshot {
    let cachedMessageCount = 0;
    for (const list of this.messagesByConv.values()) {
      cachedMessageCount += list.length;
    }
    return {
      connectionState: this.ws.getState(),
      wsUrl: this.ws.getResolvedWsUrl() || this.endpoints.wsUrl || "/ws",
      apiBaseUrl: this.endpoints.apiBaseUrl || "(同源 /api 代理)",
      userId: this.session?.userId ?? "",
      deviceId: this.session?.deviceId ?? "",
      platformId: this.session?.platformId ?? PlatformType.WEB,
      sessionId: this.session?.sessionId ?? "",
      latencyMs: this.latencyMs,
      reconnectAttempts: this.ws.getReconnectAttempts(),
      controlEventCursor: this.controlEventCursor,
      conversationCount: this.conversations.size,
      cachedMessageCount,
      lastSyncAt: this.lastSyncAt,
    };
  }

  async start(session: SessionState): Promise<void> {
    const startEpoch = ++this.sessionEpoch;
    this.cancelPendingSendBackoffs();
    if (this.persistTimer) {
      clearTimeout(this.persistTimer);
      this.persistTimer = null;
    }
    this.pendingRetrySendParams.clear();
    this.reauthPromise = null;
    this.reauthAttemptedWithoutSuccess = false;
    this.httpReauthBlockedForToken = null;
    if (this.session && typeof this.ws.disconnect === "function") {
      this.ws.disconnect();
    }
    this.session = session;
    this.conversations.clear();
    this.messagesByConv.clear();
    this.userNicknames.clear();
    this.userAvatars.clear();
    this.pendingProfileIds.clear();
    if (session.nickname && session.nickname.trim() && session.nickname.trim() !== session.userId) {
      this.userNicknames.set(session.userId, session.nickname.trim());
    }
    if (session.avatarUrl && session.avatarUrl.trim()) {
      this.userAvatars.set(session.userId, session.avatarUrl.trim());
      this.emitUserAvatars();
    }
    this.conversationCursor = { versionId: "", version: 0, idHash: 0 };
    this.controlEventCursor = 0;
    this.mutationCursors.clear();
    this.revokeTombstones.clear();
    this.coveredRangesByConv.clear();

    // 1. 优先从本地缓存恢复，并清洗历史缓存中可能残留的通知会话/通知 JSON 脏消息
    const cached = await this.cache.load(session.userId);
    if (this.sessionEpoch !== startEpoch) {
      return;
    }
    if (cached) {
      if (cached.mutationCursors) {
        for (const [convId, cursor] of Object.entries(cached.mutationCursors)) {
          this.mutationCursors.set(convId, cursor);
        }
      }
      if (cached.revokeTombstones) {
        for (const [serverMsgId, tb] of Object.entries(cached.revokeTombstones)) {
          this.revokeTombstones.set(serverMsgId, tb);
        }
      }
      for (const conv of cached.conversations) {
        if (isNotificationConversation(conv)) continue;
        const cleanConv = isRawNotificationJson(conv.lastMessagePreview || "")
          ? { ...conv, lastMessagePreview: "" }
          : conv;
        this.conversations.set(cleanConv.conversationId, cleanConv);
      }
      for (const [convId, msgs] of Object.entries(cached.messagesByConv)) {
        if (convId.startsWith("n:") || convId.startsWith("ng:")) continue;
        // 启动恢复时过滤通知脏数据以及未获服务端确认的失败/发送中临时消息，防止禁言/拒绝消息跨刷新残留
        const cleaned = msgs.filter(
          (m) =>
            !isNotificationMessage(m) &&
            !(m.seq <= 0 && (m.deliveryState === "failed" || m.deliveryState === "sending")),
        );
        if (cleaned.length > 0) {
          this.messagesByConv.set(convId, cleaned);
          const conv = this.conversations.get(convId);
          if (conv && !conv.lastMessagePreview) {
            const latest = cleaned[cleaned.length - 1];
            conv.lastMessagePreview = latest.revoked
              ? "撤回了一条消息"
              : formatMediaPreview(latest.contentType, latest.text);
          }
        }
      }
      this.conversationCursor = cached.conversationCursor;
      this.controlEventCursor = cached.controlEventCursor;
      this.emitConversations();
    }

    // 2. 启动 WebSocket 二进制网关连接
    this.ws.connect(this.endpoints.wsUrl ?? "", session.token, session.deviceId);

    // 3. 并发执行 HTTP 控制面初始化同步
    await this.bootstrapHttp();
  }

  async stop(clearUserCache = false): Promise<void> {
    this.sessionEpoch += 1;
    this.cancelPendingSendBackoffs();
    this.pendingRetrySendParams.clear();
    this.reauthPromise = null;
    this.reauthAttemptedWithoutSuccess = false;
    this.httpReauthBlockedForToken = null;
    if (typeof this.ws.disconnect === "function") {
      this.ws.disconnect();
    }
    if (this.persistTimer) {
      clearTimeout(this.persistTimer);
      this.persistTimer = null;
    }
    const prevUserId = this.session?.userId;
    this.session = null;
    this.conversations.clear();
    this.messagesByConv.clear();
    this.userNicknames.clear();
    this.userAvatars.clear();
    this.pendingProfileIds.clear();
    this.conversationCursor = { versionId: "", version: 0, idHash: 0 };
    this.controlEventCursor = 0;
    this.mutationCursors.clear();
    this.revokeTombstones.clear();
    this.coveredRangesByConv.clear();
    this.latencyMs = null;
    if (clearUserCache && prevUserId) {
      await this.cache.clear(prevUserId);
    }
  }

  reconnect(): void {
    if (!this.session) return;
    this.ws.reconnectNow();
  }

  /**
   * 触发单飞（single-flight）凭证恢复流程；并发调用会合并到同一次刷新请求。
   */
  reauthenticate(err?: WsCommandError | HttpApiError): Promise<boolean> {
    return this.handleReauthenticate(
      err ?? new WsCommandError(ErrorCode.TOKEN_INVALID, "Token invalid", ""),
    );
  }

  async bootstrapHttp(): Promise<void> {
    if (!this.session) return;
    const originEpoch = this.sessionEpoch;
    const { token, userId } = this.session;

    // 会话增量/全量同步
    try {
      const syncRes = await this.http.syncConversationsIncremental(token, userId, this.conversationCursor);
      if (!this.isSameLoginSession(originEpoch, userId)) return;
      this.httpReauthBlockedForToken = null;
      this.applyConversationSyncResult(syncRes);
    } catch (incErr) {
      if (!this.isSameLoginSession(originEpoch, userId)) return;
      if (getStructuredErrorAction(incErr) === ErrorAction.REAUTHENTICATE) {
        if (this.httpReauthBlockedForToken === token) {
          this.triggerForceLogout(
            incErr instanceof Error ? incErr.message : "登录凭证已失效，请重新登录",
          );
        } else {
          this.httpReauthBlockedForToken = token;
          void this.handleReauthenticate(incErr as HttpApiError);
        }
        return;
      }
      try {
        const all = await this.http.listAllConversations(token, userId);
        if (!this.isSameLoginSession(originEpoch, userId)) return;
        for (const c of all) {
          this.mergeConversation(c);
        }
        this.emitConversations();
      } catch (err) {
        if (!this.isSameLoginSession(originEpoch, userId)) return;
        if (getStructuredErrorAction(err) === ErrorAction.REAUTHENTICATE) {
          if (this.httpReauthBlockedForToken === token) {
            this.triggerForceLogout(
              err instanceof Error ? err.message : "登录凭证已失效，请重新登录",
            );
          } else {
            this.httpReauthBlockedForToken = token;
            void this.handleReauthenticate(err as HttpApiError);
          }
          return;
        }
        this.listener.onError?.(err instanceof Error ? err.message : "加载会话列表失败");
      }
    }

    // 先拉取已读快照与 maxSeq（补建超级大群等合成会话），再并发同步撤回增量与发送状态核对。
    await this.syncReadSnapshotsAndMaxSeqs();
    if (!this.isSameLoginSession(originEpoch, userId)) return;
    await Promise.allSettled([
      this.catchUpControlEvents(),
      this.syncAllConversationMutations(),
      this.reconcilePendingSendStatus(),
      this.refreshRoster(),
      this.refreshBlacklist(),
      this.refreshUserSettings(),
      this.refreshMyProfile(),
    ]);
    await this.refreshKnownUserProfiles().catch(() => {});

    this.lastSyncAt = Date.now();
    this.schedulePersist();
  }

  updateSelfNickname(nickname: string): void {
    this.updateSelfProfile(nickname, undefined);
  }

  updateSelfProfile(nickname?: string, avatarUrl?: string): void {
    if (!this.session) return;
    let next = { ...this.session };
    const cleanNick = nickname?.trim();
    if (cleanNick) {
      next = { ...next, nickname: cleanNick };
      this.userNicknames.set(this.session.userId, cleanNick);
    }
    if (avatarUrl !== undefined) {
      const cleanAvatar = avatarUrl.trim();
      next = { ...next, avatarUrl: cleanAvatar };
      if (cleanAvatar) {
        this.userAvatars.set(this.session.userId, cleanAvatar);
      } else {
        this.userAvatars.delete(this.session.userId);
      }
      this.emitUserAvatars();
    }
    this.session = next;
    this.reconcileDisplayNames(true);
  }

  private emitUserAvatars(): void {
    const out: Record<string, string> = {};
    for (const [k, v] of this.userAvatars.entries()) {
      out[k] = v;
    }
    this.listener.onUserAvatarsChanged?.(out);
  }

  private async syncAfterConnected(): Promise<void> {
    await this.bootstrapHttp();
    if (this.activeConversationId) {
      await this.pullLatestMessages(this.activeConversationId);
    }
  }

  private async syncReadSnapshotsAndMaxSeqs(): Promise<void> {
    if (!this.session) return;
    const originEpoch = this.sessionEpoch;
    const originUserId = this.session.userId;
    const token = this.session.token;
    const [snapshotsRes, maxSeqsRes] = await Promise.allSettled([
      this.http.getConversationReadSnapshots(token),
      this.http.getConversationMaxSeqs(token),
    ]);
    if (!this.isSameLoginSession(originEpoch, originUserId)) return;

    let changed = false;
    const outgoingStateConvIds = new Set<string>();
    if (snapshotsRes.status === "fulfilled") {
      for (const snap of snapshotsRes.value) {
        if (!snap.conversationId) continue;
        let conv = this.conversations.get(snap.conversationId);
        if (!conv) {
          // 超级大群等无持久化会话视图的已授权会话通过水位快照发现并补建本地条目。
          conv = this.buildSyntheticConversation(snap.conversationId);
          this.conversations.set(snap.conversationId, conv);
          changed = true;
        }
        conv.readSeq = Math.max(conv.readSeq, snap.readSeq);
        conv.maxSeq = Math.max(conv.maxSeq, snap.maxSeq);
        conv.unreadCount = snap.unreadCount;
        const nextPeerDeliveredSeq = Math.max(conv.peerDeliveredSeq, snap.peerDeliveredSeq ?? 0);
        if (nextPeerDeliveredSeq > conv.peerDeliveredSeq) {
          conv.peerDeliveredSeq = nextPeerDeliveredSeq;
          outgoingStateConvIds.add(snap.conversationId);
        } else if ((snap.peerDeliveredSeq ?? 0) > 0 && this.messagesByConv.has(snap.conversationId)) {
          outgoingStateConvIds.add(snap.conversationId);
        }
        const nextPeerReadSeq = Math.max(conv.peerReadSeq, snap.peerReadSeq ?? 0);
        if (nextPeerReadSeq > conv.peerReadSeq) {
          conv.peerReadSeq = nextPeerReadSeq;
          outgoingStateConvIds.add(snap.conversationId);
        } else if ((snap.peerReadSeq ?? 0) > 0 && this.messagesByConv.has(snap.conversationId)) {
          outgoingStateConvIds.add(snap.conversationId);
        }
        changed = true;
      }
    }
    for (const convId of outgoingStateConvIds) {
      this.recomputeOutgoingStates(convId);
    }
    if (maxSeqsRes.status === "fulfilled") {
      for (const item of maxSeqsRes.value) {
        if (!item.conversationId) continue;
        let conv = this.conversations.get(item.conversationId);
        if (!conv) {
          conv = this.buildSyntheticConversation(item.conversationId);
          this.conversations.set(item.conversationId, conv);
          changed = true;
        }
        if (item.maxSeq > conv.maxSeq) {
          conv.maxSeq = item.maxSeq;
          changed = true;
        }
      }
    }
    if (changed) {
      this.emitConversations();
    }
  }

  async catchUpControlEvents(): Promise<void> {
    if (!this.session) return;
    const originEpoch = this.sessionEpoch;
    const originUserId = this.session.userId;
    const token = this.session.token;
    let hasMore = true;
    let guard = 0;
    while (hasMore && guard < 10) {
      guard += 1;
      const res = await this.http.syncControlEvents(token, this.controlEventCursor, 100);
      if (!this.isSameLoginSession(originEpoch, originUserId)) return;
      for (const ev of res.events) {
        this.applyControlEvent(ev);
      }
      if (res.nextCursor > this.controlEventCursor) {
        this.controlEventCursor = res.nextCursor;
      }
      hasMore = res.hasMore && res.events.length > 0;
    }
  }

  applyControlEvent(ev: ControlEventRecord): void {
    if (ev.type === ControlEventType.READ_ADVANCED && ev.read) {
      this.handleReadNotify({
        conversationId: ev.read.conversationId || ev.conversationId,
        readerId: ev.read.readerId,
        readSeq: ev.read.readSeq,
        updatedAt: ev.read.updatedAt,
      });
    } else if (ev.type === ControlEventType.MESSAGE_REVOKED && ev.revoke) {
      this.handleRevokeNotify({
        conversationId: ev.revoke.conversationId || ev.conversationId,
        serverMsgId: ev.revoke.serverMsgId,
        operatorUserId: ev.revoke.operatorUserId,
        operatorName: ev.revoke.operatorName,
        targetSenderId: ev.revoke.targetSenderId,
        targetSenderName: ev.revoke.targetSenderName,
        revokedAt: ev.revoke.revokedAt,
        mutationVersion: ev.revoke.mutationVersion,
      });
    } else if (ev.type === ControlEventType.DELIVERY_ADVANCED && ev.delivery) {
      this.handleDeliveryNotify({
        conversationId: ev.delivery.conversationId || ev.conversationId,
        recipientId: ev.delivery.recipientId,
        deviceId: ev.delivery.deviceId,
        deliveredSeq: ev.delivery.deliveredSeq,
        updatedAt: ev.delivery.updatedAt,
      });
    } else if (ev.type === ControlEventType.MESSAGE_SEND_REJECTED && ev.sendRejected) {
      this.handleMessageSendRejected({
        ...ev.sendRejected,
        conversationId: ev.sendRejected.conversationId || ev.conversationId,
      });
    }
  }

  async syncAllConversationMutations(): Promise<void> {
    if (!this.session) return;
    const convIds = Array.from(this.conversations.keys());
    await Promise.allSettled(convIds.map((convId) => this.syncConversationMutations(convId)));
  }

  async syncConversationMutations(conversationId: string): Promise<void> {
    if (!this.session || !conversationId) return;
    if (typeof this.http.syncConversationMutations !== "function") return;
    const originEpoch = this.sessionEpoch;
    const originUserId = this.session.userId;
    const token = this.session.token;
    let cursor: MessageMutationSyncCursor = this.mutationCursors.get(conversationId) ?? {
      afterCreatedAt: 0,
      afterMutationId: "",
    };
    let guard = 0;
    while (guard < 20) {
      guard += 1;
      const res = await this.http.syncConversationMutations(token, conversationId, cursor, 100);
      if (!this.isSameLoginSession(originEpoch, originUserId)) return;
      for (const m of res.mutations) {
        if (!m.serverMsgId) continue;
        this.handleRevokeNotify({
          conversationId: m.conversationId || conversationId,
          serverMsgId: m.serverMsgId,
          operatorUserId: m.operatorUserId,
          operatorName: m.operatorName,
          targetSenderId: m.targetSenderId,
          targetSenderName: m.targetSenderName,
          revokedAt: m.revokedAt,
          mutationVersion: m.mutationVersion,
        });
      }
      const nextCursor: MessageMutationSyncCursor = {
        afterCreatedAt: res.nextCreatedAt,
        afterMutationId: res.nextMutationId,
      };
      const advanced = isMutationCursorAfter(nextCursor, cursor);
      if (advanced) {
        cursor = nextCursor;
        const current = this.mutationCursors.get(conversationId);
        if (!current || isMutationCursorAfter(cursor, current)) {
          this.mutationCursors.set(conversationId, cursor);
          this.schedulePersist();
        }
      }
      if (!res.hasMore || !advanced) {
        break;
      }
    }
  }

  async reconcilePendingSendStatus(): Promise<void> {
    if (!this.session) return;
    if (typeof this.http.checkPendingSendStatus !== "function") return;
    const originEpoch = this.sessionEpoch;
    const originUserId = this.session.userId;
    const token = this.session.token;
    const tasks: Array<{ conversationId: string; clientMsgIds: string[] }> = [];
    for (const [convId, list] of this.messagesByConv.entries()) {
      const pendingIds: string[] = [];
      for (const m of list) {
        if (m.senderId === originUserId && m.deliveryState === "broker_accepted" && m.clientMsgId) {
          if (!pendingIds.includes(m.clientMsgId)) {
            pendingIds.push(m.clientMsgId);
          }
        }
      }
      if (pendingIds.length > 0) {
        tasks.push({ conversationId: convId, clientMsgIds: pendingIds });
      }
    }
    if (tasks.length === 0) return;

    await Promise.allSettled(
      tasks.map(async ({ conversationId, clientMsgIds }) => {
        const MAX_PENDING_SEND_STATUS_BATCH = 100;
        let committedAny = false;
        let maxSeqChanged = false;
        for (let start = 0; start < clientMsgIds.length; start += MAX_PENDING_SEND_STATUS_BATCH) {
          const batch = clientMsgIds.slice(start, start + MAX_PENDING_SEND_STATUS_BATCH);
          const res = await this.http.checkPendingSendStatus(token, conversationId, batch);
          if (!this.isSameLoginSession(originEpoch, originUserId)) return;
          for (const item of res.items) {
            if (item.status === "COMMITTED") {
              const list = this.messagesByConv.get(conversationId);
              if (!list) continue;
              const idx = list.findIndex(
                (m) => m.senderId === originUserId && m.clientMsgId === item.clientMsgId,
              );
              if (idx < 0) continue;
              const prev = list[idx];
              const nextSeq = Math.max(prev.seq, item.seq ?? 0);
              const candidateMsg: MessageRecord = {
                ...prev,
                serverMsgId: item.serverMsgId || prev.serverMsgId,
                seq: nextSeq,
                status: prev.revoked ? MessageStatus.REVOKED : MessageStatus.DELIVERED,
                deliveryState:
                  deliveryStateRank(prev.deliveryState) >= deliveryStateRank("committed")
                    ? prev.deliveryState
                    : "committed",
              };
              const nextMsg = this.applyRevokeTombstone(candidateMsg);
              const conv = this.conversations.get(conversationId);
              if (conv && nextSeq > conv.maxSeq) {
                conv.maxSeq = nextSeq;
                maxSeqChanged = true;
              }
              const nextList = [...list];
              nextList[idx] = nextMsg;
              this.messagesByConv.set(conversationId, nextList);
              committedAny = true;
            } else if (item.status === "REJECTED") {
              this.handleMessageSendRejected({
                conversationId,
                serverMsgId: item.serverMsgId ?? "",
                clientMsgId: item.clientMsgId,
                senderId: originUserId,
                code: item.errorCode ?? 0,
                rejectedAt: item.rejectedAt ?? 0,
              });
            }
            // PENDING 状态保持不变，等待后续核对或推送收敛。
          }
        }
        if (committedAny) {
          this.recomputeOutgoingStates(conversationId);
          if (maxSeqChanged) {
            this.emitConversations();
          }
          this.schedulePersist();
        }
      }),
    );
  }

  async pullLatestMessages(conversationId: string): Promise<MessageRecord[]> {
    if (!this.session) return [];
    const conv = this.conversations.get(conversationId);
    const existing = this.messagesByConv.get(conversationId) ?? [];
    const localMaxSeq = existing.reduce((max, m) => Math.max(max, m.seq), 0);
    const targetMaxSeq = Math.max(conv?.maxSeq ?? 0, localMaxSeq);

    if (targetMaxSeq <= 0 && existing.length === 0) {
      // 尝试拉取 1..PAGE_SIZE 以应对尚未拿到 maxSeq 的新会话
      await this.pullSeqRange(conversationId, 1, PAGE_SIZE);
    } else if (localMaxSeq <= 0 && targetMaxSeq > 0) {
      const begin = Math.max(1, targetMaxSeq - PAGE_SIZE + 1);
      await this.pullSeqRange(conversationId, begin, targetMaxSeq);
    } else {
      const covered = this.coveredRangesByConv.get(conversationId) ?? [];
      const gaps = findUncoveredRanges(findInternalSeqGaps(existing), covered);
      for (const gap of gaps) {
        await this.pullSeqRange(conversationId, gap.beginSeq, gap.endSeq);
      }
      if (localMaxSeq > 0 && targetMaxSeq > localMaxSeq) {
        await this.pullSeqRange(conversationId, localMaxSeq + 1, targetMaxSeq);
      }
    }
    // 即使会话 maxSeq 未变化，打开/同步会话时也主动拉取增量 mutations 收敛离线撤回。
    await this.syncConversationMutations(conversationId).catch(() => {});
    return this.messagesByConv.get(conversationId) ?? [];
  }

  async loadOlderMessages(conversationId: string): Promise<{ added: number; hasMore: boolean }> {
    if (!this.session) return { added: 0, hasMore: false };
    const existing = this.messagesByConv.get(conversationId) ?? [];
    const minSeq = existing.reduce(
      (min, m) => (m.seq > 0 ? Math.min(min, m.seq) : min),
      Number.MAX_SAFE_INTEGER,
    );
    if (minSeq === Number.MAX_SAFE_INTEGER || minSeq <= 1) {
      return { added: 0, hasMore: false };
    }
    const endSeq = minSeq - 1;
    const beginSeq = Math.max(1, endSeq - PAGE_SIZE + 1);
    const beforeCount = existing.length;
    const after = await this.pullSeqRange(conversationId, beginSeq, endSeq);
    return {
      added: Math.max(0, after.length - beforeCount),
      hasMore: beginSeq > 1,
    };
  }

  private async pullSeqRange(
    conversationId: string,
    beginSeq: number,
    endSeq: number,
  ): Promise<MessageRecord[]> {
    if (!this.session || endSeq < beginSeq) {
      return this.messagesByConv.get(conversationId) ?? [];
    }
    const originEpoch = this.sessionEpoch;
    const originUserId = this.session.userId;
    let cursorBegin = beginSeq;
    let guard = 0;
    while (cursorBegin <= endSeq && guard < 20) {
      guard += 1;
      const pulled = await this.http.pullMessages(
        this.session.token,
        [{ conversationId, beginSeq: cursorBegin, endSeq }],
        PAGE_SIZE,
      );
      if (!this.isSameLoginSession(originEpoch, originUserId)) return [];
      const chunk = pulled.find((c) => c.conversationId === conversationId);
      const incoming = (chunk?.messages ?? []).filter((m) => !isNotificationMessage(m));
      if (incoming.length > 0) {
        const missingSenderIds: string[] = [];
        const enriched = incoming.map((m) => {
          const senderId = m.senderId;
          if (m.senderName && m.senderName !== senderId) {
            this.userNicknames.set(senderId, m.senderName);
            return m;
          }
          const known = this.userNicknames.get(senderId);
          if (known) {
            return { ...m, senderName: known };
          }
          if (senderId) {
            missingSenderIds.push(senderId);
          }
          return m;
        });
        this.appendMessages(conversationId, enriched);
        if (!this.isSameLoginSession(originEpoch, originUserId)) return [];
        if (isCanonicalDirectConversationId(conversationId, originUserId)) {
          const maxPeerPulled = enriched.reduce(
            (m, item) => (item.senderId !== originUserId ? Math.max(m, item.seq) : m),
            0,
          );
          if (maxPeerPulled > 0) {
            this.ws.sendDeliveryAck(conversationId, maxPeerPulled);
          }
        }
        if (missingSenderIds.length > 0) {
          void this.fetchUserNicknames(missingSenderIds);
        }
      }
      const chunkCompleted = chunk ? chunk.completed : true;
      const chunkEnd = chunk?.endSeq && chunk.endSeq > 0 ? chunk.endSeq : 0;
      const coveredEnd = chunkCompleted
        ? endSeq
        : chunkEnd >= cursorBegin
          ? chunkEnd
          : 0;
      if (coveredEnd >= cursorBegin) {
        const prev = this.coveredRangesByConv.get(conversationId) ?? [];
        this.coveredRangesByConv.set(
          conversationId,
          mergeSeqInterval(prev, { beginSeq: cursorBegin, endSeq: coveredEnd }),
        );
      }
      if (chunkCompleted || coveredEnd < cursorBegin || coveredEnd >= endSeq) {
        break;
      }
      cursorBegin = coveredEnd + 1;
    }
    return this.messagesByConv.get(conversationId) ?? [];
  }

  async sendTextMessage(
    conversationId: string,
    text: string,
    replyTo?: { serverMsgId: string; preview: string },
  ): Promise<MessageRecord> {
    if (!this.session) throw new Error("当前未登录");
    const originEpoch = this.sessionEpoch;
    const originUserId = this.session.userId;
    const trimmed = text.trim();
    if (!trimmed) throw new Error("消息内容不能为空");

    const conv = this.ensureConversationRecord(conversationId);
    if (conv.kind === "group" && conv.dismissed) {
      throw new Error("该群聊已解散，无法发送消息");
    }
    const now = Date.now();
    const clientMsgId = generateId("web");
    const attributes: Record<string, string> = {};
    if (replyTo) {
      attributes.replyToMsgId = replyTo.serverMsgId;
      attributes.replyToPreview = replyTo.preview.slice(0, 80);
    }

    const optimistic: MessageRecord = {
      localId: clientMsgId,
      conversationId,
      seq: 0,
      clientMsgId,
      serverMsgId: "",
      senderId: originUserId,
      senderName: this.session.nickname || originUserId,
      receiverId: conv.kind === "group" ? "" : conv.targetId,
      groupId: conv.kind === "group" ? conv.targetId : "",
      contentType: ContentType.TEXT,
      chatType: conv.conversationType,
      text: trimmed,
      sendTime: now,
      createTime: now,
      status: MessageStatus.CREATED,
      deliveryState: "sending",
      revoked: false,
      replyToMsgId: replyTo?.serverMsgId,
      replyToPreview: replyTo?.preview,
      attributes: Object.keys(attributes).length > 0 ? attributes : undefined,
    };

    await this.dispatchOptimisticSend(
      conversationId,
      conv,
      optimistic,
      trimmed,
      {
        clientMsgId,
        senderId: originUserId,
        receiverId: conv.kind === "group" ? "" : conv.targetId,
        groupId: conv.kind === "group" ? conv.targetId : "",
        content: encodeUtf8(trimmed),
        contentType: ContentType.TEXT,
        chatType: conv.conversationType,
        sendTime: now,
        createTime: now,
        platformCode: this.session.platformId,
        attributes: Object.keys(attributes).length > 0 ? attributes : undefined,
      },
      originEpoch,
      originUserId,
    );

    return optimistic;
  }

  async sendMediaFile(
    conversationId: string,
    file: MediaUploadInput,
    mediaType?: MediaTypeName,
    replyTo?: { serverMsgId: string; preview: string },
    dimensionsOverride?: { width?: number; height?: number; durationMs?: number },
  ): Promise<MessageRecord> {
    if (!this.session) throw new Error("当前未登录");
    const originEpoch = this.sessionEpoch;
    const originUserId = this.session.userId;
    const existingConv = this.conversations.get(conversationId);
    if (existingConv?.kind === "group" && existingConv.dismissed) {
      throw new Error("该群聊已解散，无法发送消息");
    }
    const resolvedType = mediaType ?? inferMediaTypeFromFile(file);
    const contentType = mediaTypeToContentType(resolvedType);
    if (!contentType) {
      throw new Error(`不支持发送的媒体类型: ${resolvedType}`);
    }
    const probedDimensions =
      !dimensionsOverride && resolvedType === "IMAGE" && this.readImageDimensions
        ? await this.readImageDimensions(file)
        : null;
    if (!this.isSameLoginSession(originEpoch, originUserId)) {
      throw new Error("登录会话已变更，已取消发送");
    }
    const dimensions = dimensionsOverride ?? probedDimensions ?? undefined;
    const completed = await this.http.uploadMediaFile(
      this.session!.token,
      file,
      resolvedType,
      dimensions,
    );
    if (!this.isSameLoginSession(originEpoch, originUserId)) {
      throw new Error("登录会话已变更，已取消发送");
    }
    if (!completed.attachmentToken) {
      throw new Error("服务端未签发附件发送令牌，无法发送富媒体消息");
    }

    const attachmentPayload: AttachmentPayload = {
      attachmentId: completed.media.mediaId,
      fileName: completed.media.fileName || file.name,
      mimeType: completed.media.mimeType || file.type || "application/octet-stream",
      fileSize: completed.media.fileSize || file.size,
      width: completed.media.width ?? dimensions?.width,
      height: completed.media.height ?? dimensions?.height,
      durationMs: completed.media.durationMs ?? dimensionsOverride?.durationMs,
      sha256: completed.media.checksum,
    };
    const serialized = JSON.stringify(attachmentPayload);

    const conv = this.ensureConversationRecord(conversationId);
    const now = Date.now();
    const clientMsgId = generateId("web");
    const localAttrs: Record<string, string> = {};
    if (replyTo) {
      localAttrs.replyToMsgId = replyTo.serverMsgId;
      localAttrs.replyToPreview = replyTo.preview.slice(0, 80);
    }
    const wireAttrs: Record<string, string> = {
      ...localAttrs,
      attachmentToken: completed.attachmentToken,
    };

    const optimistic: MessageRecord = {
      localId: clientMsgId,
      conversationId,
      seq: 0,
      clientMsgId,
      serverMsgId: "",
      senderId: originUserId,
      senderName: this.session!.nickname || originUserId,
      receiverId: conv.kind === "group" ? "" : conv.targetId,
      groupId: conv.kind === "group" ? conv.targetId : "",
      contentType,
      chatType: conv.conversationType,
      text: serialized,
      sendTime: now,
      createTime: now,
      status: MessageStatus.CREATED,
      deliveryState: "sending",
      revoked: false,
      replyToMsgId: replyTo?.serverMsgId,
      replyToPreview: replyTo?.preview,
      attributes: Object.keys(localAttrs).length > 0 ? localAttrs : undefined,
    };

    await this.dispatchOptimisticSend(
      conversationId,
      conv,
      optimistic,
      formatMediaPreview(contentType, serialized),
      {
        clientMsgId,
        senderId: originUserId,
        receiverId: conv.kind === "group" ? "" : conv.targetId,
        groupId: conv.kind === "group" ? conv.targetId : "",
        content: encodeUtf8(serialized),
        contentType,
        chatType: conv.conversationType,
        sendTime: now,
        createTime: now,
        platformCode: this.session!.platformId,
        attributes: wireAttrs,
      },
      originEpoch,
      originUserId,
    );

    return optimistic;
  }

  /**
   * 保留原始 clientMsgId 重试已失败的本地发送消息，避免生成新的幂等身份导致重复投递。
   * 媒体消息从当前会话内存映射恢复包含 attachmentToken 在内的发送参数。
   */
  async retryFailedMessage(conversationId: string, clientMsgId: string): Promise<MessageRecord> {
    if (!this.session) throw new Error("当前未登录");
    const originEpoch = this.sessionEpoch;
    const originUserId = this.session.userId;
    const list = this.messagesByConv.get(conversationId) ?? [];
    const selfUserId = this.session.userId;
    const target = list.find((m) => m.senderId === selfUserId && m.clientMsgId === clientMsgId);
    if (!target) {
      throw new Error("未找到可重试的消息");
    }
    const conv = this.ensureConversationRecord(conversationId);
    if (conv.kind === "group" && conv.dismissed) {
      throw new Error("该群聊已解散，无法发送消息");
    }
    const retried: MessageRecord = {
      ...target,
      status: MessageStatus.CREATED,
      deliveryState: "sending",
    };
    const preview =
      target.contentType === ContentType.TEXT
        ? target.text
        : formatMediaPreview(target.contentType, target.text);
    const savedWire = this.pendingRetrySendParams.get(clientMsgId);
    const wireMessage: ProtoMessagePayload = savedWire
      ? {
          ...savedWire,
          clientMsgId: target.clientMsgId,
          senderId: originUserId,
          platformCode: this.session.platformId,
          attributes: savedWire.attributes ? { ...savedWire.attributes } : undefined,
        }
      : {
          clientMsgId: target.clientMsgId,
          senderId: originUserId,
          receiverId: target.receiverId,
          groupId: target.groupId,
          content: encodeUtf8(target.text),
          contentType: target.contentType,
          chatType: target.chatType,
          sendTime: target.sendTime,
          createTime: target.createTime,
          platformCode: this.session.platformId,
          attributes: target.attributes,
        };
    await this.dispatchOptimisticSend(
      conversationId,
      conv,
      retried,
      preview,
      wireMessage,
      originEpoch,
      originUserId,
    );
    return retried;
  }

  private async dispatchOptimisticSend(
    conversationId: string,
    conv: ConversationRecord,
    optimistic: MessageRecord,
    preview: string,
    wireMessage: ProtoMessagePayload,
    originEpoch = this.sessionEpoch,
    originUserId = this.session?.userId ?? "",
  ): Promise<void> {
    const clientMsgId = optimistic.clientMsgId;
    const wireToSend: ProtoMessagePayload = {
      ...wireMessage,
      clientMsgId,
      attributes: wireMessage.attributes ? { ...wireMessage.attributes } : undefined,
    };
    this.pendingRetrySendParams.set(clientMsgId, {
      ...wireToSend,
      attributes: wireToSend.attributes ? { ...wireToSend.attributes } : undefined,
    });
    this.appendMessages(conversationId, [optimistic]);
    conv.lastMessagePreview = preview;
    conv.lastMessageTime = optimistic.sendTime;
    conv.updatedAt = optimistic.sendTime;
    this.emitConversations();

    try {
      const ack = await this.sendChatWithBackoff(wireToSend, originEpoch, originUserId);
      if (!this.isSameLoginSession(originEpoch, originUserId)) {
        return;
      }
      this.pendingRetrySendParams.delete(clientMsgId);
      this.handleSendAck(ack);
    } catch (err) {
      if (!this.isSameLoginSession(originEpoch, originUserId)) {
        throw err;
      }
      const action = getStructuredErrorAction(err);
      if (action === ErrorAction.REJECT) {
        this.pendingRetrySendParams.delete(clientMsgId);
        this.removeOptimisticMessage(conversationId, clientMsgId);
      } else {
        this.markOptimisticFailed(conversationId, clientMsgId);
      }
      if (conv.kind === "group" && isGroupUnavailableCode(err)) {
        this.markGroupDismissed(conv.targetId, conv.title);
        void this.refreshRoster();
      }
      throw err;
    }
  }

  private async sendChatWithBackoff(
    wireMessage: ProtoMessagePayload,
    originEpoch: number,
    originUserId: string,
  ): Promise<ProtoChatSendAckPayload> {
    let attempt = 0;
    while (true) {
      if (!this.isSameLoginSession(originEpoch, originUserId)) {
        throw new Error("登录会话已变更，发送已中止");
      }
      try {
        return await this.ws.sendChatMessage(wireMessage);
      } catch (err) {
        const action = getStructuredErrorAction(err);
        if (
          action !== ErrorAction.BACKOFF ||
          attempt >= this.sendBackoffMaxRetries ||
          !this.isSameLoginSession(originEpoch, originUserId)
        ) {
          throw err;
        }
        attempt += 1;
        const delayMs = this.sendBackoffBaseDelayMs * attempt;
        await this.waitForBackoffDelay(delayMs, originEpoch, originUserId, err);
        if (!this.isSameLoginSession(originEpoch, originUserId)) {
          throw err;
        }
      }
    }
  }

  private isSameLoginSession(originEpoch: number, originUserId: string): boolean {
    return (
      this.session !== null &&
      this.sessionEpoch === originEpoch &&
      this.session.userId === originUserId
    );
  }

  private cancelPendingSendBackoffs(): void {
    for (const cancel of Array.from(this.pendingBackoffCancellers)) {
      cancel();
    }
    this.pendingBackoffCancellers.clear();
  }

  private waitForBackoffDelay(
    delayMs: number,
    originEpoch: number,
    originUserId: string,
    abortErr: unknown,
  ): Promise<void> {
    if (delayMs <= 0) {
      return this.isSameLoginSession(originEpoch, originUserId)
        ? Promise.resolve()
        : Promise.reject(abortErr);
    }
    return new Promise<void>((resolve, reject) => {
      if (!this.isSameLoginSession(originEpoch, originUserId)) {
        reject(abortErr);
        return;
      }
      let settled = false;
      let timer: ReturnType<typeof setTimeout> | null = null;
      const cancel = () => {
        if (settled) return;
        settled = true;
        if (timer !== null) {
          clearTimeout(timer);
          timer = null;
        }
        this.pendingBackoffCancellers.delete(cancel);
        reject(abortErr);
      };
      timer = setTimeout(() => {
        if (settled) return;
        settled = true;
        timer = null;
        this.pendingBackoffCancellers.delete(cancel);
        if (!this.isSameLoginSession(originEpoch, originUserId)) {
          reject(abortErr);
          return;
        }
        resolve();
      }, delayMs);
      this.pendingBackoffCancellers.add(cancel);
    });
  }

  /**
   * 标记指定群聊会话为已解散（禁止继续输入/发送，保留历史记录并移出活跃群列表）。
   */
  markGroupDismissed(groupId: string, groupName?: string): string {
    const cleanId = groupId.trim();
    if (!cleanId) return "";
    const convId = buildGroupConversationId(cleanId);
    const conv = this.conversations.get(convId);
    const rosterGroup = this.roster.groups.find((g) => g.groupId === cleanId);
    const resolvedName =
      [groupName, rosterGroup?.groupName, conv?.title]
        .map((v) => v?.trim() || "")
        .find((v) => v && v !== cleanId && !isRawConversationId(v)) || cleanId;

    let convChanged = false;
    if (conv) {
      const nextTitle =
        resolvedName !== cleanId && (!conv.title || conv.title === cleanId || isRawConversationId(conv.title))
          ? resolvedName
          : conv.title;
      if (!conv.dismissed || conv.lastMessagePreview !== "该群聊已解散" || nextTitle !== conv.title) {
        this.conversations.set(convId, {
          ...conv,
          title: nextTitle,
          dismissed: true,
          lastMessagePreview: "该群聊已解散",
          updatedAt: Math.max(conv.updatedAt, Date.now()),
        });
        convChanged = true;
      }
    }

    if (rosterGroup) {
      this.roster = {
        ...this.roster,
        groups: this.roster.groups.filter((g) => g.groupId !== cleanId),
      };
      this.listener.onRosterChanged?.(this.roster);
    }

    if (convChanged) {
      this.emitConversations();
      this.schedulePersist();
    }
    return resolvedName;
  }

  async getMediaDownloadUrl(
    mediaId: string,
    variant: MediaVariantName = "original",
  ): Promise<string | null> {
    if (!this.session || !mediaId.trim()) return null;
    const key = `${mediaId.trim()}|${variant}`;
    const cached = this.mediaUrlCache.get(key);
    if (cached && cached.expiresAtMs - 30_000 > Date.now()) {
      return cached.url;
    }
    const grant = await this.http.createMediaDownloadGrant(
      this.session.token,
      mediaId.trim(),
      variant,
    );
    if (!grant.allowed || !grant.downloadUrl) {
      return null;
    }
    this.mediaUrlCache.set(key, {
      url: grant.downloadUrl,
      expiresAtMs: grant.expiresAtMs || Date.now() + 5 * 60_000,
    });
    return grant.downloadUrl;
  }

  async batchResolveMediaUrls(
    mediaIds: string[],
    variant: MediaVariantName = "thumbnail",
  ): Promise<Record<string, string>> {
    if (!this.session || mediaIds.length === 0) return {};
    const out: Record<string, string> = {};
    const missing: string[] = [];
    const seen = new Set<string>();
    const now = Date.now();
    for (const raw of mediaIds) {
      const id = raw.trim();
      if (!id || seen.has(id)) continue;
      seen.add(id);
      const cached = this.mediaUrlCache.get(`${id}|${variant}`);
      if (cached && cached.expiresAtMs - 30_000 > now) {
        out[id] = cached.url;
      } else {
        missing.push(id);
      }
    }
    for (let i = 0; i < missing.length; i += 50) {
      const chunk = missing.slice(i, i + 50);
      try {
        const grants = await this.http.createMediaDownloadGrants(
          this.session.token,
          chunk,
          variant,
        );
        for (const g of grants) {
          if (g.allowed && g.downloadUrl) {
            out[g.mediaId] = g.downloadUrl;
            this.mediaUrlCache.set(`${g.mediaId}|${variant}`, {
              url: g.downloadUrl,
              expiresAtMs: g.expiresAtMs || Date.now() + 5 * 60_000,
            });
          }
        }
      } catch {
        // 批量解析失败不影响消息渲染
      }
    }
    return out;
  }

  async markConversationRead(conversationId: string): Promise<void> {
    if (!this.session) return;
    const conv = this.conversations.get(conversationId);
    if (!conv) return;
    const msgs = this.messagesByConv.get(conversationId) ?? [];
    const maxLocalSeq = msgs.reduce((m, item) => Math.max(m, item.seq), conv.maxSeq);
    if (maxLocalSeq <= conv.readSeq && conv.unreadCount === 0) return;

    conv.readSeq = Math.max(conv.readSeq, maxLocalSeq);
    conv.unreadCount = 0;
    this.emitConversations();

    if (maxLocalSeq > 0) {
      this.ws.sendReadWatermark(conversationId, maxLocalSeq);
      await this.http.ackReadSeq(this.session.token, conversationId, maxLocalSeq).catch(() => {});
    }
    this.schedulePersist();
  }

  async revokeMessage(conversationId: string, serverMsgId: string): Promise<void> {
    if (!this.session) return;
    this.ws.sendRevoke(conversationId, serverMsgId, "");
    try {
      await this.http.revokeMessageHttp(this.session.token, conversationId, serverMsgId, "");
    } catch {
      // 若 WS 已受理，不阻塞 UI；错误由服务端回执或刷新同步兜底
    }
    this.handleRevokeNotify({
      conversationId,
      serverMsgId,
      operatorUserId: this.session.userId,
      operatorName: this.session.nickname || this.session.userId,
      targetSenderId: this.session.userId,
      targetSenderName: this.session.nickname || this.session.userId,
      revokedAt: Date.now(),
      mutationVersion: 1,
    });
  }

  sendTyping(conversationId: string, starting: boolean): void {
    this.ws.sendTyping(
      conversationId,
      starting ? TypingAction.START : TypingAction.STOP,
      starting ? 5 : 0,
    );
  }

  async setConversationPinned(conversationId: string, pinned: boolean): Promise<void> {
    if (!this.session) return;
    const conv = this.ensureConversationRecord(conversationId);
    conv.pinned = pinned;
    this.emitConversations();
    await this.http.setConversationSettings(this.session.token, {
      conversationId: conv.conversationId,
      conversationType: conv.conversationType,
      targetId: conv.targetId,
      pinned,
    });
    this.schedulePersist();
  }

  async setConversationReceiveOpt(conversationId: string, recvMsgOpt: number): Promise<void> {
    if (!this.session) return;
    const conv = this.ensureConversationRecord(conversationId);
    conv.receiveOpt = recvMsgOpt;
    this.emitConversations();
    await this.http.setConversationSettings(this.session.token, {
      conversationId: conv.conversationId,
      conversationType: conv.conversationType,
      targetId: conv.targetId,
      recvMsgOpt,
    });
    this.schedulePersist();
  }

  async deleteConversation(conversationId: string): Promise<void> {
    if (!this.session) return;
    await this.http.deleteConversation(this.session.token, conversationId);
    this.conversations.delete(conversationId);
    this.messagesByConv.delete(conversationId);
    this.mutationCursors.delete(conversationId);
    this.coveredRangesByConv.delete(conversationId);
    for (const [serverMsgId, tb] of this.revokeTombstones.entries()) {
      if (tb.conversationId === conversationId) {
        this.revokeTombstones.delete(serverMsgId);
      }
    }
    this.emitConversations();
    this.schedulePersist();
  }

  ensureConversationRecord(conversationId: string, title?: string): ConversationRecord {
    const existing = this.conversations.get(conversationId);
    if (existing) {
      if (title && title.trim() && existing.title !== title.trim()) {
        existing.title = title.trim();
        this.emitConversations();
      }
      return existing;
    }
    const created = this.buildSyntheticConversation(conversationId, title);
    this.conversations.set(conversationId, created);
    this.emitConversations();
    return created;
  }

  private buildSyntheticConversation(conversationId: string, title?: string): ConversationRecord {
    const derived = deriveTargetFromConversationId(conversationId, this.session?.userId ?? "");
    const resolvedTitle = this.resolveConversationTitle(
      conversationId,
      title,
      derived.targetId,
      derived.kind,
    );
    return {
      conversationId,
      conversationType: derived.chatType,
      targetId: derived.targetId,
      kind: derived.kind,
      title: resolvedTitle,
      subtitle: "",
      lastMessagePreview: "",
      lastMessageTime: Date.now(),
      unreadCount: 0,
      pinned: false,
      receiveOpt: 0,
      notification: derived.kind === "notification",
      readSeq: 0,
      maxSeq: 0,
      peerReadSeq: 0,
      peerDeliveredSeq: 0,
      updatedAt: Date.now(),
    };
  }

  // ==================== 社交 / 群组 / 用户设置 ====================

  async refreshRoster(): Promise<RosterSnapshot> {
    if (!this.session) return this.roster;
    let groupsLoaded = false;
    const [friends, incoming, outgoing, groups] = await Promise.all([
      this.http.listFriends(this.session.token).catch(() => this.roster.friends),
      this.http.listIncomingFriendRequests(this.session.token).catch(() => this.roster.incomingRequests),
      this.http.listOutgoingFriendRequests(this.session.token).catch(() => this.roster.outgoingRequests),
      this.http
        .listGroups(this.session.token)
        .then((res) => {
          groupsLoaded = true;
          return res;
        })
        .catch(() => this.roster.groups),
    ]);
    this.roster = {
      friends,
      incomingRequests: incoming,
      outgoingRequests: outgoing,
      groups,
    };
    let avatarsChanged = false;
    for (const friend of friends) {
      const display = friend.displayName?.trim();
      if (friend.userId && display && display !== friend.userId && !isRawConversationId(display)) {
        this.userNicknames.set(friend.userId, display);
      }
      const av = friend.avatarUrl?.trim();
      if (friend.userId && av && this.userAvatars.get(friend.userId) !== av) {
        this.userAvatars.set(friend.userId, av);
        avatarsChanged = true;
      }
    }
    if (avatarsChanged) {
      this.emitUserAvatars();
    }
    let dismissedChanged = false;
    if (groupsLoaded) {
      const activeGroupIds = new Set(groups.map((g) => g.groupId).filter(Boolean));
      for (const [convId, conv] of this.conversations.entries()) {
        if (conv.kind !== "group" || !conv.targetId) continue;
        const isActive = activeGroupIds.has(conv.targetId);
        if (isActive && conv.dismissed) {
          this.conversations.set(convId, { ...conv, dismissed: false });
          dismissedChanged = true;
        } else if (!isActive && !conv.dismissed) {
          this.conversations.set(convId, {
            ...conv,
            dismissed: true,
            lastMessagePreview: conv.lastMessagePreview || "该群聊已解散",
          });
          dismissedChanged = true;
        }
      }
    }
    this.listener.onRosterChanged?.(this.roster);
    if (friends.length > 0) {
      await this.fetchUserNicknames(
        friends.map((f) => f.userId),
        true,
      );
    }
    this.reconcileDisplayNames(true);
    if (dismissedChanged) {
      this.emitConversations();
      this.schedulePersist();
    }
    return this.roster;
  }

  async refreshMyProfile(): Promise<void> {
    if (!this.session) return;
    try {
      const profile = await this.http.getMyProfile(this.session.token);
      const cleanNick = profile.nickname?.trim() || this.session.nickname;
      const cleanAvatar = profile.avatarUrl?.trim() ?? "";
      const nickChanged = Boolean(cleanNick && cleanNick !== this.session.nickname);
      const avatarChanged = cleanAvatar !== (this.session.avatarUrl ?? "");
      if (nickChanged || avatarChanged) {
        this.session = { ...this.session, nickname: cleanNick, avatarUrl: cleanAvatar };
        if (cleanNick) {
          this.userNicknames.set(this.session.userId, cleanNick);
        }
        if (cleanAvatar) {
          this.userAvatars.set(this.session.userId, cleanAvatar);
          this.emitUserAvatars();
        }
        this.listener.onProfileUpdated?.(cleanNick, cleanAvatar);
        this.reconcileDisplayNames(true);
      }
    } catch {
      // 资料接口失败时沿用本地会话昵称
    }
  }

  private async refreshKnownUserProfiles(): Promise<void> {
    if (!this.session) return;
    const ids = new Set<string>();
    for (const conv of this.conversations.values()) {
      if (conv.kind === "direct" && conv.targetId) {
        ids.add(conv.targetId);
      }
    }
    for (const friend of this.roster.friends) {
      if (friend.userId) {
        ids.add(friend.userId);
      }
    }
    for (const list of this.messagesByConv.values()) {
      for (const msg of list) {
        if (msg.senderId) {
          ids.add(msg.senderId);
        }
      }
    }
    if (ids.size > 0) {
      await this.fetchUserNicknames(Array.from(ids), true);
    }
  }

  private async fetchUserNicknames(userIds: string[], forceRefresh = false): Promise<void> {
    if (!this.session) return;
    const toFetch = Array.from(
      new Set(
        userIds
          .map((id) => id.trim())
          .filter(
            (id) =>
              Boolean(id) &&
              !this.pendingProfileIds.has(id) &&
              (forceRefresh || !this.userNicknames.has(id)),
          ),
      ),
    );
    if (toFetch.length === 0) return;
    for (const id of toFetch) {
      this.pendingProfileIds.add(id);
    }
    try {
      const profiles = await this.http.getUserProfiles(this.session.token, toFetch);
      let updated = false;
      let avatarsChanged = false;
      for (const p of profiles) {
        const nick = p.nickname?.trim();
        if (p.userId && nick && this.userNicknames.get(p.userId) !== nick) {
          this.userNicknames.set(p.userId, nick);
          updated = true;
        }
        const av = p.avatarUrl?.trim() ?? "";
        if (p.userId && (this.userAvatars.get(p.userId) ?? "") !== av) {
          if (av) {
            this.userAvatars.set(p.userId, av);
          } else {
            this.userAvatars.delete(p.userId);
          }
          avatarsChanged = true;
        }
      }
      if (avatarsChanged) {
        this.emitUserAvatars();
      }
      if (updated) {
        this.reconcileDisplayNames(true);
      }
    } catch {
      // 忽略资料批量拉取异常，保留现有展示名
    } finally {
      for (const id of toFetch) {
        this.pendingProfileIds.delete(id);
      }
    }
  }

  async refreshBlacklist(): Promise<string[]> {
    if (!this.session) return [];
    this.blacklist = await this.http.listBlacklist(this.session.token);
    this.listener.onBlacklistChanged?.(this.blacklist);
    return this.blacklist;
  }

  async refreshUserSettings(): Promise<number> {
    if (!this.session) return 0;
    const res = await this.http.getUserSettings(this.session.token);
    this.userReceiveOpt = res.receiveOpt;
    this.listener.onUserReceiveOptChanged?.(this.userReceiveOpt);
    return this.userReceiveOpt;
  }

  // ==================== WS 实时事件处理 ====================

  handleIncomingWsMessage(raw: ProtoMessagePayload): void {
    if (!this.session) return;
    const text = raw.content ? decodeUtf8(raw.content) : "";

    // ContentType=7004 为 post-ACK 异步拒收控制通知：绝不落盘为聊天消息，绝不推进 maxSeq 或未读数。
    if (raw.contentType === ContentType.MESSAGE_SEND_REJECTED) {
      const payload = parseMessageSendRejectedPayload(text, raw);
      if (payload) {
        this.handleMessageSendRejected(payload);
      }
      return;
    }

    // 好友/群组/系统事件通知不进入普通聊天消息流，转为后台静默刷新联系人与群列表
    if (
      isNotificationMessage({
        chatType: raw.chatType,
        contentType: raw.contentType,
        options: raw.options,
        attributes: raw.attributes,
        text,
      })
    ) {
      const ct = raw.contentType ?? 0;
      const notifType = raw.attributes?.notificationType?.toLowerCase() ?? "";
      if (ct === ContentType.GROUP_DISMISSED || notifType === "group_dismissed") {
        const info = parseGroupDismissedNotification(raw, text);
        if (info.groupId) {
          const resolvedName = this.markGroupDismissed(info.groupId, info.groupName);
          this.listener.onGroupDismissed?.(info.groupId, resolvedName);
        }
        void this.refreshRoster();
        return;
      }
      if (ct === 208 || ct === 209) {
        void this.refreshBlacklist();
      } else {
        void this.refreshRoster();
      }
      return;
    }

    const convId = deriveConversationIdFromMessage(
      this.session.userId,
      raw.chatType ?? ChatType.PRIVATE,
      raw.senderId ?? "",
      raw.receiverId ?? "",
      raw.groupId ?? "",
    );
    if (convId.startsWith("n:") || convId.startsWith("ng:")) {
      void this.refreshRoster();
      return;
    }
    const conv = this.ensureConversationRecord(convId);
    const revoked = raw.status === MessageStatus.REVOKED;
    const attrs = raw.attributes;

    const senderId = raw.senderId ?? "";
    const resolvedSenderName =
      (senderId && this.userNicknames.get(senderId)) ||
      (senderId === this.session.userId ? this.session.nickname || senderId : senderId);

    const record: MessageRecord = {
      localId: raw.serverMsgId || raw.clientMsgId || generateId("msg"),
      conversationId: convId,
      seq: raw.seq ?? 0,
      clientMsgId: raw.clientMsgId ?? "",
      serverMsgId: raw.serverMsgId ?? "",
      senderId,
      senderName: resolvedSenderName,
      receiverId: raw.receiverId ?? "",
      groupId: raw.groupId ?? "",
      contentType: raw.contentType ?? ContentType.TEXT,
      chatType: raw.chatType ?? conv.conversationType,
      text: revoked ? "" : text,
      sendTime: raw.sendTime || raw.createTime || Date.now(),
      createTime: raw.createTime || raw.sendTime || Date.now(),
      status: raw.status ?? MessageStatus.DELIVERED,
      deliveryState:
        raw.senderId === this.session.userId
          ? (raw.seq ?? 0) > 0
            ? "committed"
            : "broker_accepted"
          : "delivered",
      revoked,
      replyToMsgId: attrs?.replyToMsgId,
      replyToPreview: attrs?.replyToPreview,
      attributes: attrs,
    };

    if (conv.kind === "group" && (!conv.title || conv.title === conv.targetId || isRawConversationId(conv.title))) {
      void this.refreshRoster();
    }
    if (senderId && !this.userNicknames.has(senderId)) {
      void this.fetchUserNicknames([senderId]);
    }

    const existingBefore = this.messagesByConv.get(convId) ?? [];
    const currentLastSeq = existingBefore.reduce(
      (max, m) => (m.seq > max ? m.seq : max),
      conv.maxSeq || 0,
    );

    this.appendMessages(convId, [record]);

    // 仅当新消息 seq 不小于当前已知最后消息 seq 时才更新会话预览与时间，避免迟到旧消息回退预览。
    const persisted =
      record.serverMsgId
        ? this.messagesByConv.get(convId)?.find((m) => m.serverMsgId === record.serverMsgId)
        : undefined;
    const effectiveRevoked = Boolean(persisted?.revoked || record.revoked);
    if (record.seq >= currentLastSeq) {
      conv.lastMessagePreview = effectiveRevoked
        ? "撤回了一条消息"
        : formatMediaPreview(record.contentType, text) || "[消息]";
      conv.lastMessageTime = record.sendTime;
      conv.updatedAt = record.sendTime;
    }
    if (record.seq > conv.maxSeq) {
      conv.maxSeq = record.seq;
    }

    const isSelf = record.senderId === this.session.userId;
    if (!isSelf) {
      if (record.seq > 0 && isCanonicalDirectConversationId(convId, this.session.userId)) {
        this.ws.sendDeliveryAck(convId, record.seq);
      }
      const isActivelyViewed =
        this.activeConversationId === convId &&
        (this.listener.isConversationActivelyViewed
          ? this.listener.isConversationActivelyViewed(convId)
          : true);
      if (isActivelyViewed) {
        void this.markConversationRead(convId);
      } else {
        conv.unreadCount += 1;
      }
    }

    this.emitConversations();
    this.listener.onIncomingMessage?.(convId, persisted ?? record);
    this.schedulePersist();
  }

  handleSendAck(ack: ProtoChatSendAckPayload): void {
    if (ack.clientMsgId) {
      this.pendingRetrySendParams.delete(ack.clientMsgId);
    }
    const selfUserId = this.session?.userId;
    for (const [convId, list] of this.messagesByConv.entries()) {
      const idx = list.findIndex(
        (m) => m.clientMsgId && m.clientMsgId === ack.clientMsgId && (!selfUserId || m.senderId === selfUserId),
      );
      if (idx >= 0) {
        const updated = [...list];
        const prev = updated[idx];
        const alreadyFailed = prev.deliveryState === "failed" || prev.status === MessageStatus.FAILED;
        updated[idx] = {
          ...prev,
          serverMsgId: ack.serverMsgId || prev.serverMsgId,
          sendTime: ack.sendTime || prev.sendTime,
          status: alreadyFailed ? MessageStatus.FAILED : MessageStatus.ACCEPTED,
          deliveryState: prev.deliveryState === "sending" ? "broker_accepted" : prev.deliveryState,
        };
        this.messagesByConv.set(convId, updated);
        this.listener.onMessagesChanged?.(convId, updated);
        this.schedulePersist();
        return;
      }
    }
  }

  /** 将已受理但被服务端异步拒收的己方消息幂等收敛为 failed，永不降级已定序/已提交消息。 */
  handleMessageSendRejected(payload: MessageSendRejectedPayload): void {
    if (!this.session) return;
    const selfUserId = this.session.userId;
    if (payload.senderId && payload.senderId !== selfUserId) {
      return;
    }
    if (!payload.serverMsgId && !payload.clientMsgId) {
      return;
    }
    const candidateConvIds = payload.conversationId
      ? this.messagesByConv.has(payload.conversationId)
        ? [payload.conversationId]
        : []
      : Array.from(this.messagesByConv.keys());

    for (const convId of candidateConvIds) {
      const list = this.messagesByConv.get(convId);
      if (!list || list.length === 0) continue;

      let idx = -1;
      if (payload.serverMsgId) {
        idx = list.findIndex(
          (m) => m.senderId === selfUserId && m.serverMsgId === payload.serverMsgId,
        );
      }
      if (idx < 0 && payload.clientMsgId) {
        idx = list.findIndex(
          (m) =>
            m.senderId === selfUserId &&
            m.clientMsgId === payload.clientMsgId &&
            (!payload.serverMsgId || !m.serverMsgId || m.serverMsgId === payload.serverMsgId),
        );
      }
      if (idx < 0) continue;

      const target = list[idx];
      if (
        target.seq > 0 ||
        deliveryStateRank(target.deliveryState) >= deliveryStateRank("committed")
      ) {
        return;
      }
      if (target.clientMsgId) {
        this.pendingRetrySendParams.delete(target.clientMsgId);
      }
      const nextServerMsgId = target.serverMsgId || payload.serverMsgId;
      const nextErrorCode = payload.code || target.errorCode;
      const nextErrorReason = payload.reason || payload.permission || target.errorReason;
      if (
        target.status === MessageStatus.FAILED &&
        target.deliveryState === "failed" &&
        target.serverMsgId === nextServerMsgId &&
        target.errorCode === nextErrorCode &&
        target.errorReason === nextErrorReason
      ) {
        return;
      }
      const next = [...list];
      next[idx] = {
        ...target,
        serverMsgId: nextServerMsgId,
        status: MessageStatus.FAILED,
        deliveryState: "failed",
        errorCode: nextErrorCode,
        errorReason: nextErrorReason,
      };
      this.messagesByConv.set(convId, next);
      this.listener.onMessagesChanged?.(convId, next);
      this.restoreConversationPreview(convId, next);
      this.listener.onMessageSendRejected?.({
        ...payload,
        conversationId: convId,
      });
      this.schedulePersist();
      return;
    }
  }

  handleDeliveryNotify(notify: ProtoChatDeliveryNotifyPayload): void {
    if (!this.session) return;
    const conv = this.conversations.get(notify.conversationId);
    if (!conv) return;
    if (notify.recipientId !== this.session.userId && notify.deliveredSeq > conv.peerDeliveredSeq) {
      conv.peerDeliveredSeq = notify.deliveredSeq;
      this.recomputeOutgoingStates(notify.conversationId);
      this.schedulePersist();
    }
  }

  handleReadNotify(notify: ProtoChatReadNotifyPayload): void {
    if (!this.session) return;
    const conv = this.conversations.get(notify.conversationId);
    if (!conv) return;
    if (notify.readerId === this.session.userId) {
      if (notify.readSeq > conv.readSeq) {
        conv.readSeq = notify.readSeq;
        if (conv.readSeq >= conv.maxSeq) {
          conv.unreadCount = 0;
        }
        this.emitConversations();
      }
    } else if (notify.readSeq > conv.peerReadSeq) {
      conv.peerReadSeq = notify.readSeq;
      this.recomputeOutgoingStates(notify.conversationId);
    }
    this.schedulePersist();
  }

  handleRevokeNotify(notify: ProtoChatRevokeNotifyPayload): void {
    if (notify.serverMsgId) {
      const prevTb = this.revokeTombstones.get(notify.serverMsgId);
      if (!prevTb || (notify.mutationVersion ?? 0) >= prevTb.mutationVersion) {
        this.revokeTombstones.set(notify.serverMsgId, {
          conversationId: notify.conversationId,
          serverMsgId: notify.serverMsgId,
          operatorUserId: notify.operatorUserId,
          operatorName: notify.operatorName,
          targetSenderId: notify.targetSenderId,
          targetSenderName: notify.targetSenderName,
          revokedAt: notify.revokedAt,
          mutationVersion: notify.mutationVersion ?? 0,
        });
      }
    }
    const list = this.messagesByConv.get(notify.conversationId);
    if (list) {
      let matched = false;
      const next = list.map((m) => {
        if (m.serverMsgId === notify.serverMsgId) {
          matched = true;
          return {
            ...m,
            revoked: true,
            status: MessageStatus.REVOKED,
            text: "",
            revokeOperatorUserId: notify.operatorUserId,
            revokeOperatorName: notify.operatorName,
            revokedAt: notify.revokedAt,
          };
        }
        return m;
      });
      if (matched) {
        this.messagesByConv.set(notify.conversationId, next);
        this.listener.onMessagesChanged?.(notify.conversationId, next);
      }
    }
    const conv = this.conversations.get(notify.conversationId);
    if (conv) {
      const latest = this.messagesByConv.get(notify.conversationId)?.at(-1);
      if (latest && latest.serverMsgId === notify.serverMsgId) {
        conv.lastMessagePreview = "撤回了一条消息";
        this.emitConversations();
      }
    }
    this.schedulePersist();
  }

  private handleTypingNotify(notify: ProtoChatTypingNotifyPayload): void {
    if (!this.session || notify.senderId === this.session.userId) return;
    if (notify.action === TypingAction.STOP) {
      this.listener.onTypingChanged?.(notify.conversationId, null);
    } else {
      const expiresAt = notify.expiresAt > Date.now() ? notify.expiresAt : Date.now() + 5_000;
      this.listener.onTypingChanged?.(notify.conversationId, {
        senderId: notify.senderId,
        expiresAt,
      });
    }
  }

  private handleForceLogout(notify: ProtoForceLogoutNotifyPayload): void {
    this.triggerForceLogout(notify.reason || "您的账号已在其他终端下线");
  }

  private handleReauthenticate(err: WsCommandError | HttpApiError): Promise<boolean> {
    if (this.reauthPromise) {
      return this.reauthPromise;
    }
    if (!this.session) {
      return Promise.resolve(false);
    }
    if (!this.refreshAuth || this.reauthAttemptedWithoutSuccess) {
      this.triggerForceLogout(err.message || "登录凭证已失效，请重新登录");
      return Promise.resolve(false);
    }

    const originEpoch = this.sessionEpoch;
    const originUserId = this.session.userId;
    const sessionSnapshot = this.session;
    this.reauthAttemptedWithoutSuccess = true;

    let task!: Promise<boolean>;
    task = (async (): Promise<boolean> => {
      try {
        const refreshed = await this.refreshAuth!(sessionSnapshot, err);
        if (!this.isSameLoginSession(originEpoch, originUserId)) {
          return false;
        }
        const nextToken =
          typeof refreshed === "string"
            ? refreshed.trim()
            : refreshed && typeof refreshed === "object"
              ? refreshed.token?.trim() ?? ""
              : "";
        if (!nextToken) {
          this.triggerForceLogout(err.message || "登录凭证已失效，请重新登录");
          return false;
        }
        const nextSession: SessionState = {
          ...this.session!,
          token: nextToken,
          ...(typeof refreshed === "object" && refreshed
            ? {
                sessionId: refreshed.sessionId ?? this.session!.sessionId,
                expireAt: refreshed.expireAt ?? this.session!.expireAt,
              }
            : {}),
        };
        this.session = nextSession;
        this.httpReauthBlockedForToken = null;
        this.listener.onSessionRefreshed?.(nextSession);
        const targetWsUrl = this.endpoints.wsUrl || this.ws.getResolvedWsUrl() || "";
        this.ws.connect(targetWsUrl, nextSession.token, nextSession.deviceId);
        return true;
      } catch (refreshErr) {
        if (this.isSameLoginSession(originEpoch, originUserId)) {
          const reason =
            refreshErr instanceof Error && refreshErr.message
              ? refreshErr.message
              : err.message || "登录凭证恢复失败，请重新登录";
          this.triggerForceLogout(reason);
        }
        return false;
      } finally {
        if (this.reauthPromise === task) {
          this.reauthPromise = null;
        }
      }
    })();

    this.reauthPromise = task;
    return task;
  }

  private triggerForceLogout(reason: string): void {
    this.sessionEpoch += 1;
    this.cancelPendingSendBackoffs();
    if (this.persistTimer) {
      clearTimeout(this.persistTimer);
      this.persistTimer = null;
    }
    this.pendingRetrySendParams.clear();
    this.reauthPromise = null;
    this.reauthAttemptedWithoutSuccess = false;
    this.httpReauthBlockedForToken = null;
    this.mutationCursors.clear();
    this.revokeTombstones.clear();
    this.coveredRangesByConv.clear();
    this.session = null;
    if (typeof this.ws.getState === "function" && this.ws.getState() !== "disconnected") {
      this.ws.disconnect();
    }
    this.listener.onForceLogout?.(reason);
  }

  // ==================== 内部辅助 ====================

  private applyConversationSyncResult(res: {
    cursor: ConversationSyncCursor;
    full: boolean;
    insert: ConversationRecord[];
    update: ConversationRecord[];
    delete: string[];
  }): void {
    this.conversationCursor = res.cursor;
    if (res.full) {
      const nextMap = new Map<string, ConversationRecord>();
      for (const item of [...res.insert, ...res.update]) {
        if (isNotificationConversation(item)) continue;
        const cleanItem = isRawNotificationJson(item.lastMessagePreview || "")
          ? { ...item, lastMessagePreview: "" }
          : item;
        const prev = this.conversations.get(cleanItem.conversationId);
        nextMap.set(cleanItem.conversationId, mergeConvFields(prev, cleanItem));
      }
      this.conversations = nextMap;
    } else {
      for (const id of res.delete) {
        this.conversations.delete(id);
      }
      for (const item of [...res.insert, ...res.update]) {
        if (isNotificationConversation(item)) continue;
        const cleanItem = isRawNotificationJson(item.lastMessagePreview || "")
          ? { ...item, lastMessagePreview: "" }
          : item;
        this.mergeConversation(cleanItem);
      }
    }
    this.reconcileDisplayNames(false);
    this.emitConversations();
  }

  private mergeConversation(incoming: ConversationRecord): void {
    if (isNotificationConversation(incoming)) return;
    const prev = this.conversations.get(incoming.conversationId);
    const merged = mergeConvFields(prev, incoming);
    merged.title = this.resolveConversationTitle(
      merged.conversationId,
      merged.title,
      merged.targetId,
      merged.kind,
    );
    this.conversations.set(incoming.conversationId, merged);
  }

  private resolveConversationTitle(
    conversationId: string,
    rawTitle: string | undefined,
    targetId: string,
    kind: "direct" | "group" | "notification",
  ): string {
    const cleanRaw =
      rawTitle && rawTitle.trim() !== conversationId && !isRawConversationId(rawTitle)
        ? rawTitle.trim()
        : "";
    if (kind === "group") {
      const group = this.roster.groups.find((g) => g.groupId === targetId);
      const groupName = group?.groupName?.trim() || "";
      if (groupName && groupName !== targetId && !isRawConversationId(groupName)) {
        return groupName;
      }
      return cleanRaw || targetId || conversationId;
    }
    if (kind === "direct") {
      const profileNick = targetId ? this.userNicknames.get(targetId)?.trim() || "" : "";
      if (profileNick && !isRawConversationId(profileNick) && (profileNick !== targetId || !cleanRaw)) {
        return profileNick;
      }
      const friend = this.roster.friends.find((f) => f.userId === targetId);
      const friendName = friend?.displayName?.trim() || "";
      if (friendName && !isRawConversationId(friendName) && (friendName !== targetId || !cleanRaw)) {
        return friendName;
      }
      return cleanRaw || targetId || conversationId;
    }
    return cleanRaw || targetId || conversationId;
  }

  private reconcileDisplayNames(emitUpdates: boolean): void {
    let convsChanged = false;
    for (const [convId, conv] of this.conversations.entries()) {
      const nextTitle = this.resolveConversationTitle(
        conv.conversationId,
        conv.title,
        conv.targetId,
        conv.kind,
      );
      if (nextTitle && nextTitle !== conv.title) {
        this.conversations.set(convId, { ...conv, title: nextTitle });
        convsChanged = true;
      }
    }

    let msgsChanged = false;
    for (const [convId, list] of this.messagesByConv.entries()) {
      let listDirty = false;
      const nextList = list.map((msg) => {
        const better = msg.senderId ? this.userNicknames.get(msg.senderId) : undefined;
        if (better && msg.senderName !== better) {
          listDirty = true;
          return { ...msg, senderName: better };
        }
        return msg;
      });
      if (listDirty) {
        this.messagesByConv.set(convId, nextList);
        msgsChanged = true;
        if (emitUpdates) {
          this.listener.onMessagesChanged?.(convId, nextList);
        }
      }
    }

    if (emitUpdates && convsChanged) {
      this.emitConversations();
    }
    if (convsChanged || msgsChanged) {
      this.schedulePersist();
    }
  }

  private applyRevokeTombstone(msg: MessageRecord): MessageRecord {
    if (!msg.serverMsgId) return msg;
    const tb = this.revokeTombstones.get(msg.serverMsgId);
    if (!tb) return msg;
    if (msg.revoked && !msg.text) return msg;
    return {
      ...msg,
      revoked: true,
      status: MessageStatus.REVOKED,
      text: "",
      revokeOperatorUserId: tb.operatorUserId || msg.revokeOperatorUserId,
      revokeOperatorName: tb.operatorName || msg.revokeOperatorName,
      revokedAt: tb.revokedAt || msg.revokedAt,
    };
  }

  private appendMessages(conversationId: string, incoming: MessageRecord[]): void {
    const conv = this.conversations.get(conversationId);
    const prev = this.messagesByConv.get(conversationId) ?? [];
    const tombstonedIncoming = incoming.map((m) => this.applyRevokeTombstone(m));
    const merged = mergeConversationMessages(
      prev,
      tombstonedIncoming,
      this.session?.userId ?? "",
      conv?.peerDeliveredSeq ?? 0,
      conv?.peerReadSeq ?? 0,
    ).map((m) => this.applyRevokeTombstone(m));
    this.messagesByConv.set(conversationId, merged);
    this.listener.onMessagesChanged?.(conversationId, merged);
  }

  private recomputeOutgoingStates(conversationId: string): void {
    const conv = this.conversations.get(conversationId);
    const list = this.messagesByConv.get(conversationId);
    if (!conv || !list || !this.session) return;
    const next = mergeConversationMessages(
      list,
      [],
      this.session.userId,
      conv.peerDeliveredSeq,
      conv.peerReadSeq,
    );
    this.messagesByConv.set(conversationId, next);
    this.listener.onMessagesChanged?.(conversationId, next);
  }

  private removeOptimisticMessage(conversationId: string, clientMsgId: string): void {
    const list = this.messagesByConv.get(conversationId);
    if (!list) return;
    const selfUserId = this.session?.userId;
    const next = list.filter(
      (m) => !(m.clientMsgId === clientMsgId && (!selfUserId || m.senderId === selfUserId)),
    );
    this.messagesByConv.set(conversationId, next);
    this.listener.onMessagesChanged?.(conversationId, next);
    this.restoreConversationPreview(conversationId, next);
    this.schedulePersist();
  }

  private markOptimisticFailed(conversationId: string, clientMsgId: string): void {
    const list = this.messagesByConv.get(conversationId);
    if (!list) return;
    const selfUserId = this.session?.userId;
    const next = list.map((m) =>
      m.clientMsgId === clientMsgId && (!selfUserId || m.senderId === selfUserId)
        ? { ...m, status: MessageStatus.FAILED, deliveryState: "failed" as const }
        : m,
    );
    this.messagesByConv.set(conversationId, next);
    this.listener.onMessagesChanged?.(conversationId, next);
    this.restoreConversationPreview(conversationId, next);
  }

  private restoreConversationPreview(conversationId: string, list: MessageRecord[]): void {
    const conv = this.conversations.get(conversationId);
    if (!conv) return;
    const latestValid = [...list]
      .reverse()
      .find((m) => m.deliveryState !== "failed" && m.status !== MessageStatus.FAILED);
    if (latestValid) {
      conv.lastMessagePreview = latestValid.revoked
        ? "撤回了一条消息"
        : formatMediaPreview(latestValid.contentType, latestValid.text);
      conv.lastMessageTime = latestValid.sendTime || latestValid.createTime || conv.lastMessageTime;
    } else {
      conv.lastMessagePreview = "";
    }
    this.emitConversations();
  }

  private getPersistableMessages(): Record<string, MessageRecord[]> {
    const out: Record<string, MessageRecord[]> = {};
    for (const [k, v] of this.messagesByConv.entries()) {
      out[k] = v
        .filter(
          (m) => !(m.seq <= 0 && (m.deliveryState === "failed" || m.deliveryState === "sending")),
        )
        .map(stripSensitiveWireAttributes);
    }
    return out;
  }

  private emitConversations(): void {
    this.listener.onConversationsChanged?.(this.getConversations());
  }

  private schedulePersist(): void {
    if (!this.session) return;
    if (this.persistTimer) clearTimeout(this.persistTimer);
    this.persistTimer = setTimeout(() => {
      this.persistTimer = null;
      if (!this.session) return;
      const mutationCursors: Record<string, MessageMutationSyncCursor> = {};
      for (const [k, v] of this.mutationCursors.entries()) {
        mutationCursors[k] = v;
      }
      const revokeTombstones: Record<string, RevokeTombstone> = {};
      for (const [k, v] of this.revokeTombstones.entries()) {
        revokeTombstones[k] = v;
      }
      void this.cache.save({
        userId: this.session.userId,
        conversations: this.getConversations(),
        messagesByConv: this.getPersistableMessages(),
        conversationCursor: this.conversationCursor,
        controlEventCursor: this.controlEventCursor,
        mutationCursors,
        revokeTombstones,
        updatedAt: Date.now(),
      });
    }, 400);
  }
}

function mediaTypeToContentType(mediaType: MediaTypeName): number {
  switch (mediaType) {
    case "IMAGE":
      return ContentType.IMAGE;
    case "VOICE":
      return ContentType.VOICE;
    case "VIDEO":
      return ContentType.VIDEO;
    case "FILE":
      return ContentType.FILE;
    default:
      return 0;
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

function mergeConvFields(
  prev: ConversationRecord | undefined,
  next: ConversationRecord,
): ConversationRecord {
  if (!prev) return next;
  return {
    ...next,
    readSeq: Math.max(prev.readSeq, next.readSeq),
    maxSeq: Math.max(prev.maxSeq, next.maxSeq),
    peerReadSeq: Math.max(prev.peerReadSeq, next.peerReadSeq),
    peerDeliveredSeq: Math.max(prev.peerDeliveredSeq, next.peerDeliveredSeq),
    lastMessagePreview: next.lastMessagePreview || prev.lastMessagePreview,
    lastMessageTime: Math.max(prev.lastMessageTime, next.lastMessageTime),
    dismissed: Boolean(prev.dismissed || next.dismissed),
  };
}

function parseMessageSendRejectedPayload(
  text: string,
  raw: ProtoMessagePayload,
): MessageSendRejectedPayload | null {
  const trimmed = text.trim();
  if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
    return null;
  }
  try {
    const parsed = JSON.parse(trimmed) as Record<string, unknown>;
    if (!parsed || typeof parsed !== "object") {
      return null;
    }
    const conversationId =
      typeof parsed.conversationId === "string" && parsed.conversationId.trim()
        ? parsed.conversationId.trim()
        : raw.groupId?.trim()
          ? buildGroupConversationId(raw.groupId)
          : "";
    return {
      conversationId,
      serverMsgId: typeof parsed.serverMsgId === "string" ? parsed.serverMsgId : "",
      clientMsgId: typeof parsed.clientMsgId === "string" ? parsed.clientMsgId : "",
      senderId: typeof parsed.senderId === "string" ? parsed.senderId : "",
      code: Number(parsed.code ?? 0),
      permission: typeof parsed.permission === "string" ? parsed.permission : undefined,
      reason: typeof parsed.reason === "string" ? parsed.reason : undefined,
      rejectedAt: Number(parsed.rejectedAt ?? raw.sendTime ?? raw.createTime ?? 0),
    };
  } catch {
    return null;
  }
}

function parseGroupDismissedNotification(
  raw: ProtoMessagePayload,
  text: string,
): { groupId: string; groupName: string } {
  let payloadGroupId = "";
  let payloadGroupName = "";
  const trimmed = text.trim();
  if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
    try {
      const parsed = JSON.parse(trimmed) as { groupId?: unknown; groupName?: unknown };
      if (typeof parsed.groupId === "string") payloadGroupId = parsed.groupId.trim();
      if (typeof parsed.groupName === "string") payloadGroupName = parsed.groupName.trim();
    } catch {
      // 非 JSON 载荷时回退读取 attributes / groupId 字段
    }
  }
  const groupId =
    raw.attributes?.groupId?.trim() || raw.groupId?.trim() || payloadGroupId;
  const groupName =
    raw.attributes?.groupName?.trim() || payloadGroupName;
  return { groupId, groupName };
}

function stripSensitiveWireAttributes(record: MessageRecord): MessageRecord {
  if (!record.attributes || !("attachmentToken" in record.attributes)) {
    return record;
  }
  const rest = { ...record.attributes };
  delete rest.attachmentToken;
  return {
    ...record,
    attributes: Object.keys(rest).length > 0 ? rest : undefined,
  };
}

function getStructuredErrorAction(err: unknown): ErrorActionName | null {
  if (err instanceof WsCommandError || err instanceof HttpApiError) {
    return err.action;
  }
  return null;
}

function getStructuredErrorCode(err: unknown): number | null {
  if (err instanceof WsCommandError || err instanceof HttpApiError) {
    return err.code;
  }
  return null;
}

function isGroupUnavailableCode(err: unknown): boolean {
  const code = getStructuredErrorCode(err);
  return (
    code === ErrorCode.GROUP_NOT_FOUND ||
    code === ErrorCode.GROUP_UNAVAILABLE ||
    code === ErrorCode.GROUP_NOT_MEMBER
  );
}

/** 检测本地消息列表中已定序 seq 的内部空洞区间（例如 [1, 100, 102] -> [{2,99}, {101,101}]）。 */
export function findInternalSeqGaps(
  messages: MessageRecord[],
): Array<{ beginSeq: number; endSeq: number }> {
  const seqSet = new Set<number>();
  for (const m of messages) {
    if (m.seq > 0) {
      seqSet.add(m.seq);
    }
  }
  if (seqSet.size < 2) {
    return [];
  }
  const sorted = Array.from(seqSet).sort((a, b) => a - b);
  const gaps: Array<{ beginSeq: number; endSeq: number }> = [];
  for (let i = 1; i < sorted.length; i += 1) {
    const prev = sorted[i - 1];
    const curr = sorted[i];
    if (curr > prev + 1) {
      gaps.push({ beginSeq: prev + 1, endSeq: curr - 1 });
    }
  }
  return gaps;
}

function isMutationCursorAfter(
  next: MessageMutationSyncCursor,
  prev: MessageMutationSyncCursor,
): boolean {
  if (next.afterCreatedAt > prev.afterCreatedAt) return true;
  if (next.afterCreatedAt < prev.afterCreatedAt) return false;
  return Boolean(next.afterMutationId) && next.afterMutationId > prev.afterMutationId;
}

function mergeSeqInterval(
  existing: Array<{ beginSeq: number; endSeq: number }>,
  incoming: { beginSeq: number; endSeq: number },
): Array<{ beginSeq: number; endSeq: number }> {
  const all = [...existing, incoming].sort((a, b) => a.beginSeq - b.beginSeq || a.endSeq - b.endSeq);
  const merged: Array<{ beginSeq: number; endSeq: number }> = [];
  for (const iv of all) {
    if (iv.endSeq < iv.beginSeq) continue;
    const last = merged[merged.length - 1];
    if (!last || iv.beginSeq > last.endSeq + 1) {
      merged.push({ beginSeq: iv.beginSeq, endSeq: iv.endSeq });
    } else if (iv.endSeq > last.endSeq) {
      last.endSeq = iv.endSeq;
    }
  }
  return merged;
}

function findUncoveredRanges(
  targets: Array<{ beginSeq: number; endSeq: number }>,
  covered: Array<{ beginSeq: number; endSeq: number }>,
): Array<{ beginSeq: number; endSeq: number }> {
  if (covered.length === 0) return targets;
  const result: Array<{ beginSeq: number; endSeq: number }> = [];
  for (const target of targets) {
    let cur = target.beginSeq;
    for (const cov of covered) {
      if (cov.endSeq < cur) continue;
      if (cov.beginSeq > target.endSeq) break;
      if (cov.beginSeq > cur) {
        result.push({ beginSeq: cur, endSeq: cov.beginSeq - 1 });
      }
      cur = Math.max(cur, cov.endSeq + 1);
      if (cur > target.endSeq) break;
    }
    if (cur <= target.endSeq) {
      result.push({ beginSeq: cur, endSeq: target.endSeq });
    }
  }
  return result;
}
