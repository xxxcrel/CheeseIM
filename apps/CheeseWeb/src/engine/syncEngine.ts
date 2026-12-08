import { CheeseHttpClient } from "../protocol/httpClient";
import type {
  ProtoChatDeliveryNotifyPayload,
  ProtoChatReadNotifyPayload,
  ProtoChatRevokeNotifyPayload,
  ProtoChatSendAckPayload,
  ProtoChatTypingNotifyPayload,
  ProtoForceLogoutNotifyPayload,
  ProtoMessagePayload,
} from "../protocol/protoCodec";
import { CheeseWsClient } from "../protocol/wsClient";
import {
  ChatType,
  ContentType,
  ControlEventType,
  MessageStatus,
  PlatformType,
  TypingAction,
  type ConnectionStatus,
  type ControlEventRecord,
  type ConversationRecord,
  type ConversationSyncCursor,
  type DiagnosticsSnapshot,
  type EndpointConfig,
  type MessageRecord,
  type RosterSnapshot,
  type SessionState,
  type TypingState,
} from "../types/im";
import {
  decodeUtf8,
  deriveConversationIdFromMessage,
  deriveTargetFromConversationId,
  encodeUtf8,
  generateId,
  isNotificationConversation,
  isNotificationMessage,
  isRawNotificationJson,
} from "../utils/format";
import { UserCacheStore } from "./storage";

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
  onForceLogout?: (reason: string) => void;
  onError?: (message: string) => void;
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

/**
 * 合并并去重同一会话的消息列表：优先按 serverMsgId / clientMsgId 合并，按 seq 升序排列。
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

  const upsert = (msg: MessageRecord) => {
    let key: string | undefined;
    if (msg.serverMsgId && serverIndex.has(msg.serverMsgId)) {
      key = serverIndex.get(msg.serverMsgId);
    } else if (msg.clientMsgId && clientIndex.has(msg.clientMsgId)) {
      key = clientIndex.get(msg.clientMsgId);
    } else if (byKey.has(msg.localId)) {
      key = msg.localId;
    }

    const prev = key ? byKey.get(key) : undefined;
    const merged: MessageRecord = prev
      ? {
          ...prev,
          ...msg,
          localId: prev.localId,
          seq: msg.seq > 0 ? msg.seq : prev.seq,
          serverMsgId: msg.serverMsgId || prev.serverMsgId,
          clientMsgId: msg.clientMsgId || prev.clientMsgId,
          text: msg.revoked || prev.revoked ? "" : msg.text || prev.text,
          revoked: msg.revoked || prev.revoked,
          revokeOperatorUserId: msg.revokeOperatorUserId || prev.revokeOperatorUserId,
          revokeOperatorName: msg.revokeOperatorName || prev.revokeOperatorName,
          revokedAt: msg.revokedAt || prev.revokedAt,
          replyToMsgId: msg.replyToMsgId || prev.replyToMsgId,
          replyToPreview: msg.replyToPreview || prev.replyToPreview,
        }
      : { ...msg };

    // 根据对端高水位派生发送方消息状态
    if (merged.senderId === selfUserId && merged.seq > 0 && merged.deliveryState !== "failed") {
      if (peerReadSeq >= merged.seq) {
        merged.deliveryState = "read";
      } else if (peerDeliveredSeq >= merged.seq) {
        merged.deliveryState = "delivered";
      } else if (merged.deliveryState === "sending") {
        merged.deliveryState = "broker_accepted";
      }
    }

    const finalKey = merged.localId;
    byKey.set(finalKey, merged);
    if (merged.clientMsgId) clientIndex.set(merged.clientMsgId, finalKey);
    if (merged.serverMsgId) serverIndex.set(merged.serverMsgId, finalKey);
  };

  for (const m of existing) upsert(m);
  for (const m of incoming) upsert(m);

  const sorted = Array.from(byKey.values()).sort((a, b) => {
    if (a.seq > 0 && b.seq > 0 && a.seq !== b.seq) return a.seq - b.seq;
    if (a.seq > 0 && b.seq <= 0) return -1;
    if (a.seq <= 0 && b.seq > 0) return 1;
    return a.sendTime - b.sendTime;
  });

  return sorted.slice(-MAX_MESSAGES_PER_CONV);
}

/**
 * CheeseWeb 同步与状态协调引擎。
 * 统一驱动 HTTP 控制面拉取、WebSocket 实时推送、已读/送达水位推进与本地缓存持久化。
 */
export class CheeseSyncEngine {
  readonly http: CheeseHttpClient;
  readonly ws: CheeseWsClient;
  private readonly cache: UserCacheStore;
  private readonly listener: SyncEngineListener;

  private session: SessionState | null = null;
  private endpoints: EndpointConfig;
  private conversations = new Map<string, ConversationRecord>();
  private messagesByConv = new Map<string, MessageRecord[]>();
  private conversationCursor: ConversationSyncCursor = { versionId: "", version: 0, idHash: 0 };
  private controlEventCursor = 0;
  private roster: RosterSnapshot = {
    friends: [],
    incomingRequests: [],
    outgoingRequests: [],
    groups: [],
  };
  private blacklist: string[] = [];
  private userReceiveOpt = 0;
  private latencyMs: number | null = null;
  private lastSyncAt: number | null = null;
  private persistTimer: ReturnType<typeof setTimeout> | null = null;
  private activeConversationId = "";

  constructor(endpoints: EndpointConfig, listener: SyncEngineListener = {}, cache?: UserCacheStore) {
    this.endpoints = endpoints;
    this.listener = listener;
    this.cache = cache ?? new UserCacheStore();
    this.http = new CheeseHttpClient(endpoints.apiBaseUrl);
    this.ws = new CheeseWsClient({
      onStateChange: (state, attempts) => this.listener.onConnectionChanged?.(state, attempts),
      onAuthenticated: () => {
        void this.syncAfterConnected();
      },
      onChatMessage: (msg) => this.handleIncomingWsMessage(msg),
      onChatSendAck: (ack) => this.handleSendAck(ack),
      onChatReadNotify: (notify) => this.handleReadNotify(notify),
      onChatRevokeNotify: (notify) => this.handleRevokeNotify(notify),
      onChatTypingNotify: (notify) => this.handleTypingNotify(notify),
      onChatDeliveryNotify: (notify) => this.handleDeliveryNotify(notify),
      onForceLogout: (notify) => this.handleForceLogout(notify),
      onError: (err) => this.listener.onError?.(err.message || `协议错误 (${err.code})`),
      onLatency: (ms) => {
        this.latencyMs = ms;
        this.listener.onLatencyChanged?.(ms);
      },
    });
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
    this.session = session;
    this.conversations.clear();
    this.messagesByConv.clear();
    this.conversationCursor = { versionId: "", version: 0, idHash: 0 };
    this.controlEventCursor = 0;

    // 1. 优先从本地缓存恢复，并清洗历史缓存中可能残留的通知会话/通知 JSON 脏消息
    const cached = await this.cache.load(session.userId);
    if (cached) {
      for (const conv of cached.conversations) {
        if (isNotificationConversation(conv)) continue;
        const cleanConv = isRawNotificationJson(conv.lastMessagePreview || "")
          ? { ...conv, lastMessagePreview: "" }
          : conv;
        this.conversations.set(cleanConv.conversationId, cleanConv);
      }
      for (const [convId, msgs] of Object.entries(cached.messagesByConv)) {
        if (convId.startsWith("n:") || convId.startsWith("ng:")) continue;
        const cleaned = msgs.filter((m) => !isNotificationMessage(m));
        if (cleaned.length > 0) {
          this.messagesByConv.set(convId, cleaned);
          const conv = this.conversations.get(convId);
          if (conv && !conv.lastMessagePreview) {
            const latest = cleaned[cleaned.length - 1];
            conv.lastMessagePreview = latest.revoked ? "撤回了一条消息" : latest.text;
          }
        }
      }
      this.conversationCursor = cached.conversationCursor;
      this.controlEventCursor = cached.controlEventCursor;
      this.emitConversations();
    }

    // 2. 启动 WebSocket 二进制网关连接
    this.ws.connect(this.endpoints.wsUrl, session.token, session.deviceId);

    // 3. 并发执行 HTTP 控制面初始化同步
    await this.bootstrapHttp();
  }

  async stop(clearUserCache = false): Promise<void> {
    this.ws.disconnect();
    if (this.persistTimer) {
      clearTimeout(this.persistTimer);
      this.persistTimer = null;
    }
    const prevUserId = this.session?.userId;
    this.session = null;
    this.conversations.clear();
    this.messagesByConv.clear();
    this.conversationCursor = { versionId: "", version: 0, idHash: 0 };
    this.controlEventCursor = 0;
    this.latencyMs = null;
    if (clearUserCache && prevUserId) {
      await this.cache.clear(prevUserId);
    }
  }

  reconnect(): void {
    if (!this.session) return;
    this.ws.reconnectNow();
  }

  async bootstrapHttp(): Promise<void> {
    if (!this.session) return;
    const { token, userId } = this.session;

    // 会话增量/全量同步
    try {
      const syncRes = await this.http.syncConversationsIncremental(token, userId, this.conversationCursor);
      this.applyConversationSyncResult(syncRes);
    } catch {
      try {
        const all = await this.http.listAllConversations(token, userId);
        for (const c of all) {
          this.mergeConversation(c);
        }
        this.emitConversations();
      } catch (err) {
        this.listener.onError?.(err instanceof Error ? err.message : "加载会话列表失败");
      }
    }

    // 读取已读快照与 maxSeq
    await Promise.allSettled([
      this.syncReadSnapshotsAndMaxSeqs(),
      this.catchUpControlEvents(),
      this.refreshRoster(),
      this.refreshBlacklist(),
      this.refreshUserSettings(),
    ]);

    this.lastSyncAt = Date.now();
    this.schedulePersist();
  }

  private async syncAfterConnected(): Promise<void> {
    await this.bootstrapHttp();
    if (this.activeConversationId) {
      await this.pullLatestMessages(this.activeConversationId);
    }
  }

  private async syncReadSnapshotsAndMaxSeqs(): Promise<void> {
    if (!this.session) return;
    const [snapshotsRes, maxSeqsRes] = await Promise.allSettled([
      this.http.getConversationReadSnapshots(this.session.token),
      this.http.getConversationMaxSeqs(this.session.token),
    ]);

    let changed = false;
    if (snapshotsRes.status === "fulfilled") {
      for (const snap of snapshotsRes.value) {
        const conv = this.conversations.get(snap.conversationId);
        if (conv) {
          conv.readSeq = Math.max(conv.readSeq, snap.readSeq);
          conv.maxSeq = Math.max(conv.maxSeq, snap.maxSeq);
          conv.unreadCount = snap.unreadCount;
          changed = true;
        }
      }
    }
    if (maxSeqsRes.status === "fulfilled") {
      for (const item of maxSeqsRes.value) {
        const conv = this.conversations.get(item.conversationId);
        if (conv && item.maxSeq > conv.maxSeq) {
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
    let hasMore = true;
    let guard = 0;
    while (hasMore && guard < 10) {
      guard += 1;
      const res = await this.http.syncControlEvents(this.session.token, this.controlEventCursor, 100);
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
    }
  }

  async pullLatestMessages(conversationId: string): Promise<MessageRecord[]> {
    if (!this.session) return [];
    const conv = this.conversations.get(conversationId);
    const existing = this.messagesByConv.get(conversationId) ?? [];
    const localMaxSeq = existing.reduce((max, m) => Math.max(max, m.seq), 0);
    const targetMaxSeq = Math.max(conv?.maxSeq ?? 0, localMaxSeq);

    if (targetMaxSeq <= 0 && existing.length === 0) {
      // 尝试拉取 1..50 以应对尚未拿到 maxSeq 的新会话
      return this.pullSeqRange(conversationId, 1, PAGE_SIZE);
    }
    if (localMaxSeq > 0 && targetMaxSeq > localMaxSeq) {
      return this.pullSeqRange(conversationId, localMaxSeq + 1, targetMaxSeq);
    }
    if (existing.length === 0 && targetMaxSeq > 0) {
      const begin = Math.max(1, targetMaxSeq - PAGE_SIZE + 1);
      return this.pullSeqRange(conversationId, begin, targetMaxSeq);
    }
    return existing;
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
    const pulled = await this.http.pullMessages(
      this.session.token,
      [{ conversationId, beginSeq, endSeq }],
      PAGE_SIZE,
    );
    const chunk = pulled.find((c) => c.conversationId === conversationId);
    const incoming = (chunk?.messages ?? []).filter((m) => !isNotificationMessage(m));
    if (incoming.length > 0) {
      this.appendMessages(conversationId, incoming);
      const maxPulled = incoming.reduce((m, item) => Math.max(m, item.seq), 0);
      if (maxPulled > 0) {
        this.ws.sendDeliveryAck(conversationId, maxPulled);
      }
    }
    return this.messagesByConv.get(conversationId) ?? [];
  }

  async sendTextMessage(
    conversationId: string,
    text: string,
    replyTo?: { serverMsgId: string; preview: string },
  ): Promise<MessageRecord> {
    if (!this.session) throw new Error("当前未登录");
    const trimmed = text.trim();
    if (!trimmed) throw new Error("消息内容不能为空");

    const conv = this.ensureConversationRecord(conversationId);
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
      senderId: this.session.userId,
      senderName: this.session.nickname || this.session.userId,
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

    this.appendMessages(conversationId, [optimistic]);
    conv.lastMessagePreview = trimmed;
    conv.lastMessageTime = now;
    conv.updatedAt = now;
    this.emitConversations();

    try {
      const ack = await this.ws.sendChatMessage({
        clientMsgId,
        senderId: this.session.userId,
        receiverId: conv.kind === "group" ? "" : conv.targetId,
        groupId: conv.kind === "group" ? conv.targetId : "",
        content: encodeUtf8(trimmed),
        contentType: ContentType.TEXT,
        chatType: conv.conversationType,
        sendTime: now,
        createTime: now,
        platformCode: this.session.platformId,
        attributes: Object.keys(attributes).length > 0 ? attributes : undefined,
      });
      this.handleSendAck(ack);
    } catch (err) {
      this.markOptimisticFailed(conversationId, clientMsgId);
      throw err;
    }

    return optimistic;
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
    this.emitConversations();
    this.schedulePersist();
  }

  ensureConversationRecord(conversationId: string, title?: string): ConversationRecord {
    const existing = this.conversations.get(conversationId);
    if (existing) return existing;
    const derived = deriveTargetFromConversationId(conversationId, this.session?.userId ?? "");
    const created: ConversationRecord = {
      conversationId,
      conversationType: derived.chatType,
      targetId: derived.targetId,
      kind: derived.kind,
      title: title || derived.targetId || conversationId,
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
    this.conversations.set(conversationId, created);
    this.emitConversations();
    return created;
  }

  // ==================== 社交 / 群组 / 用户设置 ====================

  async refreshRoster(): Promise<RosterSnapshot> {
    if (!this.session) return this.roster;
    const [friends, incoming, outgoing, groups] = await Promise.all([
      this.http.listFriends(this.session.token).catch(() => this.roster.friends),
      this.http.listIncomingFriendRequests(this.session.token).catch(() => this.roster.incomingRequests),
      this.http.listOutgoingFriendRequests(this.session.token).catch(() => this.roster.outgoingRequests),
      this.http.listGroups(this.session.token).catch(() => this.roster.groups),
    ]);
    this.roster = {
      friends,
      incomingRequests: incoming,
      outgoingRequests: outgoing,
      groups,
    };
    this.listener.onRosterChanged?.(this.roster);
    return this.roster;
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

    const record: MessageRecord = {
      localId: raw.serverMsgId || raw.clientMsgId || generateId("msg"),
      conversationId: convId,
      seq: raw.seq ?? 0,
      clientMsgId: raw.clientMsgId ?? "",
      serverMsgId: raw.serverMsgId ?? "",
      senderId: raw.senderId ?? "",
      senderName: raw.senderId ?? "",
      receiverId: raw.receiverId ?? "",
      groupId: raw.groupId ?? "",
      contentType: raw.contentType ?? ContentType.TEXT,
      chatType: raw.chatType ?? conv.conversationType,
      text: revoked ? "" : text,
      sendTime: raw.sendTime || raw.createTime || Date.now(),
      createTime: raw.createTime || raw.sendTime || Date.now(),
      status: raw.status ?? MessageStatus.DELIVERED,
      deliveryState: raw.senderId === this.session.userId ? "broker_accepted" : "delivered",
      revoked,
      replyToMsgId: attrs?.replyToMsgId,
      replyToPreview: attrs?.replyToPreview,
      attributes: attrs,
    };

    this.appendMessages(convId, [record]);

    conv.lastMessagePreview = revoked ? "撤回了一条消息" : text || "[消息]";
    conv.lastMessageTime = record.sendTime;
    conv.updatedAt = record.sendTime;
    if (record.seq > conv.maxSeq) {
      conv.maxSeq = record.seq;
    }

    const isSelf = record.senderId === this.session.userId;
    if (!isSelf) {
      if (record.seq > 0) {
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
    this.listener.onIncomingMessage?.(convId, record);
    this.schedulePersist();
  }

  handleSendAck(ack: ProtoChatSendAckPayload): void {
    for (const [convId, list] of this.messagesByConv.entries()) {
      const idx = list.findIndex((m) => m.clientMsgId && m.clientMsgId === ack.clientMsgId);
      if (idx >= 0) {
        const updated = [...list];
        updated[idx] = {
          ...updated[idx],
          serverMsgId: ack.serverMsgId || updated[idx].serverMsgId,
          sendTime: ack.sendTime || updated[idx].sendTime,
          status: MessageStatus.ACCEPTED,
          deliveryState:
            updated[idx].deliveryState === "sending" ? "broker_accepted" : updated[idx].deliveryState,
        };
        this.messagesByConv.set(convId, updated);
        this.listener.onMessagesChanged?.(convId, updated);
        this.schedulePersist();
        return;
      }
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
    this.listener.onForceLogout?.(notify.reason || "您的账号已在其他终端下线");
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
    this.emitConversations();
  }

  private mergeConversation(incoming: ConversationRecord): void {
    if (isNotificationConversation(incoming)) return;
    const prev = this.conversations.get(incoming.conversationId);
    this.conversations.set(incoming.conversationId, mergeConvFields(prev, incoming));
  }

  private appendMessages(conversationId: string, incoming: MessageRecord[]): void {
    const conv = this.conversations.get(conversationId);
    const prev = this.messagesByConv.get(conversationId) ?? [];
    const merged = mergeConversationMessages(
      prev,
      incoming,
      this.session?.userId ?? "",
      conv?.peerDeliveredSeq ?? 0,
      conv?.peerReadSeq ?? 0,
    );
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

  private markOptimisticFailed(conversationId: string, clientMsgId: string): void {
    const list = this.messagesByConv.get(conversationId);
    if (!list) return;
    const next = list.map((m) =>
      m.clientMsgId === clientMsgId
        ? { ...m, status: MessageStatus.FAILED, deliveryState: "failed" as const }
        : m,
    );
    this.messagesByConv.set(conversationId, next);
    this.listener.onMessagesChanged?.(conversationId, next);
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
      void this.cache.save({
        userId: this.session.userId,
        conversations: this.getConversations(),
        messagesByConv: this.getAllCachedMessages(),
        conversationCursor: this.conversationCursor,
        controlEventCursor: this.controlEventCursor,
        updatedAt: Date.now(),
      });
    }, 400);
  }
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
  };
}
