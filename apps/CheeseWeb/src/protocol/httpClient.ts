import {
  ChatType,
  ControlEventType,
  type ControlEventRecord,
  type ConversationRecord,
  type ConversationSyncCursor,
  type FriendRecord,
  type FriendRequestRecord,
  type GroupRecord,
  type MessageRecord,
  PlatformType,
  type ReadSnapshot,
} from "../types/im";
import { decodeMessageContentPayload, deriveTargetFromConversationId } from "../utils/format";

export interface ConversationSyncResult {
  cursor: ConversationSyncCursor;
  full: boolean;
  insert: ConversationRecord[];
  update: ConversationRecord[];
  delete: string[];
  readStateChangedConversationIds: string[];
}

export interface ControlEventSyncResult {
  events: ControlEventRecord[];
  nextCursor: number;
  hasMore: boolean;
}

export interface PullSeqRange {
  conversationId: string;
  beginSeq: number;
  endSeq: number;
}

export interface PulledConversationMessages {
  conversationId: string;
  endSeq: number;
  completed: boolean;
  messages: MessageRecord[];
}

export interface PhoneQuickLoginResult {
  userId: string;
  nickname: string;
  token: string;
  expireAt: number;
}

export interface CreatedGroupResult {
  groupId: string;
  groupName: string;
  membershipVersion: number;
  memberCount: number;
}

export class HttpApiError extends Error {
  readonly status: number;

  constructor(status: number, message: string) {
    super(message);
    this.name = "HttpApiError";
    this.status = status;
  }
}

/**
 * CheeseIM HTTP 控制面客户端。
 * 所有路径与 JSON 字段严格对齐 server/services/api-server/controller/*。
 */
export class CheeseHttpClient {
  private baseUrl: string;

  constructor(baseUrl = "") {
    this.baseUrl = baseUrl.replace(/\/+$/, "");
  }

  setBaseUrl(baseUrl: string): void {
    this.baseUrl = baseUrl.replace(/\/+$/, "");
  }

  getBaseUrl(): string {
    return this.baseUrl;
  }

  // ==================== Dev/Local S2S 快捷登录与群组管理 ====================

  /**
   * 本地开发快捷登录：校验手机号及默认密码（后 6 位）-> 同步用户资料 -> 签发 HS256 IM Token。
   * 生产环境应由业务后端签发 Token，客户端仅使用 Direct Token 模式或业务登录接口。
   */
  async loginWithPhone(
    serverApiSecret: string,
    phone: string,
    password: string,
    deviceId: string,
    platformId: number = PlatformType.WEB,
  ): Promise<PhoneQuickLoginResult> {
    const cleanPhone = phone.trim();
    const cleanPwd = password.trim();
    if (!/^\d{6,20}$/.test(cleanPhone)) {
      throw new Error("请输入 6~20 位纯数字手机号");
    }
    if (cleanPwd !== cleanPhone.slice(-6)) {
      throw new Error("密码错误（开发模式默认密码为手机号后 6 位）");
    }
    if (!serverApiSecret.trim()) {
      throw new Error("未配置 X-IM-Server-Secret");
    }

    const userId = cleanPhone;
    const defaultNickname = `用户${cleanPhone.slice(-4)}`;

    await this.syncServerUser(serverApiSecret, userId, defaultNickname, true);
    const issued = await this.issueServerToken(serverApiSecret, userId, deviceId, platformId);
    return {
      userId,
      nickname: issued.nickname || defaultNickname,
      token: issued.token,
      expireAt: issued.expireAt,
    };
  }

  async syncServerUser(
    serverApiSecret: string,
    userId: string,
    nickname: string,
    createOnly = false,
  ): Promise<void> {
    const payload: Record<string, unknown> = {
      userId: userId.trim(),
      nickname: nickname.trim(),
    };
    if (createOnly) {
      payload.createOnly = true;
    }
    await this.requestServerApi(serverApiSecret, "/api/server/users/sync", [payload]);
  }

  async issueServerToken(
    serverApiSecret: string,
    userId: string,
    deviceId: string,
    platformId: number = PlatformType.WEB,
  ): Promise<{ token: string; expireAt: number; nickname?: string }> {
    const resp = await this.requestServerApi<{
      token?: string;
      expireAt?: number;
      nickname?: string;
    }>(
      serverApiSecret,
      "/api/server/tokens",
      { userId, deviceId, platformId },
    );
    if (!resp?.token) {
      throw new Error("服务端返回空 IM Token");
    }
    return {
      token: resp.token,
      expireAt: resp.expireAt ?? 0,
      nickname: resp.nickname?.trim() || undefined,
    };
  }

  async createGroupS2S(
    serverApiSecret: string,
    creatorUserId: string,
    groupName: string,
    memberUserIds: string[],
  ): Promise<CreatedGroupResult> {
    const uniqueMembers = Array.from(
      new Set([creatorUserId, ...memberUserIds].map((id) => id.trim()).filter(Boolean)),
    );
    return this.requestServerApi<CreatedGroupResult>(serverApiSecret, "/api/server/groups", {
      groupName: groupName.trim(),
      creatorUserId: creatorUserId.trim(),
      memberUserIds: uniqueMembers,
    });
  }

  async addGroupMembersS2S(
    serverApiSecret: string,
    groupId: string,
    userIds: string[],
  ): Promise<void> {
    const clean = userIds.map((u) => u.trim()).filter(Boolean);
    if (!groupId.trim() || clean.length === 0) throw new Error("群 ID 与成员列表不能为空");
    await this.requestServerApi(
      serverApiSecret,
      `/api/server/groups/${encodeURIComponent(groupId.trim())}/members`,
      { userIds: clean },
    );
  }

  async removeGroupMembersS2S(
    serverApiSecret: string,
    groupId: string,
    userIds: string[],
  ): Promise<void> {
    const clean = userIds.map((u) => u.trim()).filter(Boolean);
    if (!groupId.trim() || clean.length === 0) throw new Error("群 ID 与成员列表不能为空");
    await this.requestServerApi(
      serverApiSecret,
      `/api/server/groups/${encodeURIComponent(groupId.trim())}/members/remove`,
      { userIds: clean },
    );
  }

  async dismissGroupS2S(serverApiSecret: string, groupId: string): Promise<void> {
    if (!groupId.trim()) throw new Error("群 ID 不能为空");
    await this.requestServerApi(
      serverApiSecret,
      `/api/server/groups/${encodeURIComponent(groupId.trim())}/dismiss`,
      {},
    );
  }

  // ==================== Auth 自助接口 ====================

  async logout(token: string): Promise<void> {
    await this.requestJson("POST", "/api/auth/logout", token, {});
  }

  async kickoffDevice(token: string, deviceId: string): Promise<void> {
    await this.requestJson(
      "POST",
      `/api/auth/devices/${encodeURIComponent(deviceId.trim())}/kickoff`,
      token,
      {},
    );
  }

  async kickoffAll(token: string, userId: string): Promise<void> {
    await this.requestJson(
      "POST",
      `/api/auth/kickoff-all/${encodeURIComponent(userId.trim())}`,
      token,
      {},
    );
  }

  // ==================== 会话与消息控制面 ====================

  async listConversations(token: string, selfUserId: string): Promise<ConversationRecord[]> {
    const raw = await this.requestJson<RawConversation[]>("GET", "/api/im/conversations", token);
    return (raw ?? []).map((item) => mapConversation(item, selfUserId));
  }

  async listAllConversations(token: string, selfUserId: string): Promise<ConversationRecord[]> {
    const raw = await this.requestJson<RawConversation[]>("GET", "/api/im/conversations/all", token);
    return (raw ?? []).map((item) => mapConversation(item, selfUserId));
  }

  async syncConversationsIncremental(
    token: string,
    selfUserId: string,
    cursor: ConversationSyncCursor,
  ): Promise<ConversationSyncResult> {
    const params = new URLSearchParams();
    if (cursor.versionId) params.set("versionId", cursor.versionId);
    params.set("version", String(cursor.version || 0));
    params.set("idHash", String(cursor.idHash || 0));

    const raw = await this.requestJson<{
      versionId?: string;
      version?: number;
      idHash?: number;
      full?: boolean;
      insert?: RawConversation[];
      update?: RawConversation[];
      delete?: string[];
      readStateChangedConversationIds?: string[];
    }>("GET", `/api/im/conversations/sync/incremental?${params.toString()}`, token);

    return {
      cursor: {
        versionId: raw?.versionId ?? "",
        version: raw?.version ?? 0,
        idHash: raw?.idHash ?? 0,
      },
      full: Boolean(raw?.full),
      insert: (raw?.insert ?? []).map((item) => mapConversation(item, selfUserId)),
      update: (raw?.update ?? []).map((item) => mapConversation(item, selfUserId)),
      delete: raw?.delete ?? [],
      readStateChangedConversationIds: raw?.readStateChangedConversationIds ?? [],
    };
  }

  async setConversationSettings(
    token: string,
    params: {
      conversationId: string;
      conversationType: number;
      targetId: string;
      pinned?: boolean;
      recvMsgOpt?: number;
      draftText?: string;
    },
  ): Promise<void> {
    await this.requestJson("PUT", "/api/im/conversations", token, params);
  }

  async deleteConversation(token: string, conversationId: string): Promise<void> {
    await this.requestJson(
      "DELETE",
      `/api/im/conversations/${encodeURIComponent(conversationId)}`,
      token,
    );
  }

  async getConversationMaxSeqs(token: string): Promise<Array<{ conversationId: string; maxSeq: number }>> {
    const raw = await this.requestJson<Array<{ conversationId: string; maxSeq: number }>>(
      "GET",
      "/api/im/conversations/max-seqs",
      token,
    );
    return raw ?? [];
  }

  async getConversationReadSnapshots(token: string): Promise<ReadSnapshot[]> {
    const raw = await this.requestJson<ReadSnapshot[]>(
      "GET",
      "/api/im/conversations/read-snapshots",
      token,
    );
    return raw ?? [];
  }

  async pullMessages(
    token: string,
    ranges: PullSeqRange[],
    limitPerConversation = 50,
  ): Promise<PulledConversationMessages[]> {
    const raw = await this.requestJson<{
      conversations?: Array<{
        conversationId: string;
        endSeq: number;
        completed: boolean;
        messages?: RawSyncMessage[];
      }>;
    }>("POST", "/api/im/conversations/sync/pull", token, {
      limitPerConversation,
      ranges,
    });

    return (raw?.conversations ?? []).map((conv) => ({
      conversationId: conv.conversationId,
      endSeq: conv.endSeq ?? 0,
      completed: Boolean(conv.completed),
      messages: (conv.messages ?? []).map((m) => mapSyncMessage(conv.conversationId, m)),
    }));
  }

  async ackReadSeq(token: string, conversationId: string, readSeq: number): Promise<void> {
    await this.requestJson(
      "PUT",
      `/api/im/conversations/${encodeURIComponent(conversationId)}/read-seq`,
      token,
      { readSeq },
    );
  }

  async revokeMessageHttp(
    token: string,
    conversationId: string,
    serverMsgId: string,
    reason = "",
  ): Promise<void> {
    await this.requestJson(
      "POST",
      `/api/im/conversations/${encodeURIComponent(conversationId)}/messages/revoke`,
      token,
      { serverMsgId, reason },
    );
  }

  async syncControlEvents(
    token: string,
    cursor: number,
    limit = 100,
  ): Promise<ControlEventSyncResult> {
    const params = new URLSearchParams({
      cursor: String(cursor || 0),
      limit: String(limit),
    });
    const raw = await this.requestJson<{
      events?: Array<{
        eventId: string;
        cursor: number;
        conversationId: string;
        type: number;
        payload?: string;
        createdAt: number;
        expiresAt: number;
      }>;
      nextCursor?: number;
      hasMore?: boolean;
    }>("GET", `/api/im/conversations/control-events?${params.toString()}`, token);

    const events: ControlEventRecord[] = (raw?.events ?? []).map((item) => {
      const ev: ControlEventRecord = {
        eventId: item.eventId,
        cursor: item.cursor,
        conversationId: item.conversationId,
        type: item.type,
        createdAt: item.createdAt,
        expiresAt: item.expiresAt,
      };
      if (item.payload) {
        try {
          const parsed = JSON.parse(item.payload) as Record<string, unknown>;
          if (item.type === ControlEventType.READ_ADVANCED) {
            ev.read = {
              conversationId: String(parsed.conversationId ?? item.conversationId),
              readerId: String(parsed.readerId ?? ""),
              readSeq: Number(parsed.readSeq ?? 0),
              updatedAt: Number(parsed.updatedAt ?? item.createdAt),
            };
          } else if (item.type === ControlEventType.MESSAGE_REVOKED) {
            ev.revoke = {
              conversationId: String(parsed.conversationId ?? item.conversationId),
              serverMsgId: String(parsed.serverMsgId ?? ""),
              operatorUserId: String(parsed.operatorUserId ?? ""),
              operatorName: String(parsed.operatorName ?? ""),
              targetSenderId: String(parsed.targetSenderId ?? ""),
              targetSenderName: String(parsed.targetSenderName ?? ""),
              revokedAt: Number(parsed.revokedAt ?? item.createdAt),
              mutationVersion: Number(parsed.mutationVersion ?? 0),
            };
          } else if (item.type === ControlEventType.DELIVERY_ADVANCED) {
            ev.delivery = {
              conversationId: String(parsed.conversationId ?? item.conversationId),
              recipientId: String(parsed.recipientId ?? ""),
              deviceId: String(parsed.deviceId ?? ""),
              deliveredSeq: Number(parsed.deliveredSeq ?? 0),
              updatedAt: Number(parsed.updatedAt ?? item.createdAt),
            };
          }
        } catch {
          // 忽略无法解析的扩展 payload
        }
      }
      return ev;
    });

    return {
      events,
      nextCursor: raw?.nextCursor ?? cursor,
      hasMore: Boolean(raw?.hasMore),
    };
  }

  // ==================== 社交（好友 / 申请 / 黑名单） ====================

  async listFriends(token: string): Promise<FriendRecord[]> {
    const raw = await this.requestJson<
      Array<{ friendId?: string; remark?: string; pinned?: boolean; createdAt?: number }>
    >("GET", "/api/im/friends", token);
    return (raw ?? []).map((f) => ({
      userId: f.friendId ?? "",
      displayName: f.remark || f.friendId || "",
      pinned: Boolean(f.pinned),
      createdAt: f.createdAt ?? 0,
    }));
  }

  async listIncomingFriendRequests(token: string): Promise<FriendRequestRecord[]> {
    return this.fetchFriendRequests(token, "/api/im/friends/requests/incoming");
  }

  async listOutgoingFriendRequests(token: string): Promise<FriendRequestRecord[]> {
    return this.fetchFriendRequests(token, "/api/im/friends/requests/outgoing");
  }

  async sendFriendRequest(token: string, friendUserId: string, requestMessage: string): Promise<void> {
    await this.requestJson("POST", "/api/im/friends/requests", token, {
      friendUserId: friendUserId.trim(),
      requestMessage: requestMessage.trim(),
    });
  }

  async acceptFriendRequest(token: string, friendUserId: string): Promise<void> {
    await this.requestJson("POST", "/api/im/friends/requests/accept", token, {
      friendUserId: friendUserId.trim(),
    });
  }

  async rejectFriendRequest(token: string, friendUserId: string): Promise<void> {
    await this.requestJson("POST", "/api/im/friends/requests/reject", token, {
      friendUserId: friendUserId.trim(),
    });
  }

  async cancelFriendRequest(token: string, friendUserId: string): Promise<void> {
    await this.requestJson("POST", "/api/im/friends/requests/cancel", token, {
      friendUserId: friendUserId.trim(),
    });
  }

  async listBlacklist(token: string): Promise<string[]> {
    const raw = await this.requestJson<string[]>("GET", "/api/im/blacklist", token);
    return raw ?? [];
  }

  async blockUser(token: string, targetUserId: string): Promise<void> {
    await this.requestJson("POST", "/api/im/blacklist", token, {
      targetUserId: targetUserId.trim(),
    });
  }

  async unblockUser(token: string, targetUserId: string): Promise<void> {
    await this.requestJson(
      "DELETE",
      `/api/im/blacklist/${encodeURIComponent(targetUserId.trim())}`,
      token,
    );
  }

  // ==================== 群组 & 用户全局设置 ====================

  async listGroups(token: string): Promise<GroupRecord[]> {
    const raw = await this.requestJson<
      Array<{ groupId?: string; groupName?: string; avatarUrl?: string }>
    >("GET", "/api/im/groups", token);
    return (raw ?? []).map((g) => ({
      groupId: g.groupId ?? "",
      groupName: g.groupName || g.groupId || "",
      avatarUrl: g.avatarUrl ?? "",
    }));
  }

  async getMyProfile(token: string): Promise<{ userId: string; nickname: string; avatarUrl: string }> {
    const raw = await this.requestJson<{ userId?: string; nickname?: string; avatarUrl?: string }>(
      "GET",
      "/api/im/user/profile",
      token,
    );
    return {
      userId: raw?.userId ?? "",
      nickname: raw?.nickname ?? "",
      avatarUrl: raw?.avatarUrl ?? "",
    };
  }

  async getUserProfiles(
    token: string,
    userIds: string[],
  ): Promise<Array<{ userId: string; nickname: string; avatarUrl: string }>> {
    const cleaned = Array.from(new Set(userIds.map((id) => id.trim()).filter(Boolean)));
    if (cleaned.length === 0) return [];
    const raw = await this.requestJson<
      Array<{ userId?: string; nickname?: string; avatarUrl?: string }>
    >("POST", "/api/im/user/profiles", token, { userIds: cleaned });
    return (raw ?? [])
      .filter((item) => Boolean(item?.userId))
      .map((item) => ({
        userId: item.userId ?? "",
        nickname: item.nickname ?? "",
        avatarUrl: item.avatarUrl ?? "",
      }));
  }

  async getUserSettings(token: string): Promise<{ receiveOpt: number }> {
    const raw = await this.requestJson<{ receiveOpt?: number }>(
      "GET",
      "/api/im/user/settings",
      token,
    );
    return { receiveOpt: raw?.receiveOpt ?? 0 };
  }

  async updateUserSettings(token: string, receiveOpt: number): Promise<void> {
    await this.requestJson("PUT", "/api/im/user/settings", token, { receiveOpt });
  }

  // ==================== 内部请求工具 ====================

  private async fetchFriendRequests(token: string, path: string): Promise<FriendRequestRecord[]> {
    const raw = await this.requestJson<
      Array<{
        fromUserId?: string;
        toUserId?: string;
        reqMsg?: string;
        handleResult?: number;
        handleMsg?: string;
        handlerUserId?: string;
        handleTime?: number;
        createTime?: number;
        updatedAt?: number;
      }>
    >("GET", path, token);
    return (raw ?? []).map((item) => ({
      fromUserId: item.fromUserId ?? "",
      toUserId: item.toUserId ?? "",
      requestMessage: item.reqMsg ?? "",
      status: item.handleResult ?? 0,
      handleMessage: item.handleMsg ?? "",
      handlerUserId: item.handlerUserId ?? "",
      handleTime: item.handleTime ?? 0,
      createTime: item.createTime ?? 0,
      updatedAt: item.updatedAt ?? 0,
    }));
  }

  private async requestServerApi<T = unknown>(
    serverApiSecret: string,
    path: string,
    body: unknown,
  ): Promise<T> {
    const resp = await fetch(`${this.baseUrl}${path}`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-IM-Server-Secret": serverApiSecret.trim(),
      },
      body: JSON.stringify(body),
    });
    return this.handleResponse<T>(resp);
  }

  private async requestJson<T = void>(
    method: string,
    path: string,
    token: string,
    body?: unknown,
  ): Promise<T> {
    const headers: Record<string, string> = {
      "Content-Type": "application/json",
    };
    if (token) {
      headers.Authorization = `Bearer ${token}`;
    }
    const resp = await fetch(`${this.baseUrl}${path}`, {
      method,
      headers,
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    return this.handleResponse<T>(resp);
  }

  private async handleResponse<T>(resp: Response): Promise<T> {
    if (!resp.ok) {
      let detail = "";
      try {
        const text = await resp.text();
        if (text) {
          try {
            const parsed = JSON.parse(text) as { message?: string; error?: string };
            detail = parsed.message || parsed.error || text;
          } catch {
            detail = text;
          }
        }
      } catch {
        // 忽略读取错误
      }
      throw new HttpApiError(resp.status, detail || `HTTP ${resp.status}`);
    }
    if (resp.status === 204) {
      return undefined as T;
    }
    const text = await resp.text();
    if (!text.trim()) {
      return undefined as T;
    }
    return JSON.parse(text) as T;
  }
}

interface RawConversation {
  conversationId?: string;
  conversationType?: number;
  targetId?: string;
  receiveOpt?: number;
  unreadCount?: number;
  pinned?: boolean;
  kind?: string;
  title?: string;
  subtitle?: string;
  lastMessagePreview?: string;
  lastMessageTime?: number;
  notification?: boolean;
  updatedAt?: number;
}

interface RawSyncMessage {
  seq?: number;
  clientMsgId?: string;
  serverMsgId?: string;
  senderId?: string;
  senderNickName?: string;
  receiverId?: string;
  groupId?: string;
  contentType?: number;
  chatType?: number;
  sessionType?: number;
  content?: string;
  sendTime?: number;
  createTime?: number;
  status?: number;
  attributes?: Record<string, string>;
}

function mapConversation(raw: RawConversation, selfUserId: string): ConversationRecord {
  const convId = raw.conversationId ?? "";
  const derived = deriveTargetFromConversationId(convId, selfUserId);
  const rawKind = (raw.kind ?? "").toLowerCase();
  const kind: "direct" | "group" | "notification" =
    rawKind === "group" || raw.conversationType === ChatType.GROUP
      ? "group"
      : rawKind === "notification" || raw.notification
        ? "notification"
        : derived.kind;

  return {
    conversationId: convId,
    conversationType: raw.conversationType || derived.chatType,
    targetId: raw.targetId || derived.targetId,
    kind,
    title: raw.title || raw.targetId || derived.targetId || convId,
    subtitle: raw.subtitle ?? "",
    lastMessagePreview: raw.lastMessagePreview ?? "",
    lastMessageTime: raw.lastMessageTime ?? raw.updatedAt ?? 0,
    unreadCount: raw.unreadCount ?? 0,
    pinned: Boolean(raw.pinned),
    receiveOpt: raw.receiveOpt ?? 0,
    notification: Boolean(raw.notification),
    readSeq: 0,
    maxSeq: 0,
    peerReadSeq: 0,
    peerDeliveredSeq: 0,
    updatedAt: raw.updatedAt ?? raw.lastMessageTime ?? 0,
  };
}

function mapSyncMessage(conversationId: string, raw: RawSyncMessage): MessageRecord {
  const seq = raw.seq ?? 0;
  const serverMsgId = raw.serverMsgId ?? "";
  const clientMsgId = raw.clientMsgId ?? "";
  const status = raw.status ?? 2;
  const revoked = status === 5;
  const attrs = raw.attributes ?? undefined;
  return {
    localId: serverMsgId || clientMsgId || `${conversationId}:${seq}`,
    conversationId,
    seq,
    clientMsgId,
    serverMsgId,
    senderId: raw.senderId ?? "",
    senderName: raw.senderNickName || raw.senderId || "",
    receiverId: raw.receiverId ?? "",
    groupId: raw.groupId ?? "",
    contentType: raw.contentType ?? 101,
    chatType: raw.chatType ?? raw.sessionType ?? ChatType.PRIVATE,
    text: revoked ? "" : decodeMessageContentPayload(raw.content),
    sendTime: raw.sendTime ?? raw.createTime ?? Date.now(),
    createTime: raw.createTime ?? raw.sendTime ?? Date.now(),
    status,
    deliveryState: "delivered",
    revoked,
    replyToMsgId: attrs?.replyToMsgId,
    replyToPreview: attrs?.replyToPreview,
    attributes: attrs,
  };
}
