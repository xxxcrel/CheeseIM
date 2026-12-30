import {
  ChatType,
  ControlEventType,
  ErrorAction,
  type ErrorActionName,
  getErrorAction,
  lookupErrorSpec,
  type ControlEventRecord,
  type ConversationRecord,
  type ConversationSyncCursor,
  type FetchLike,
  type FriendRecord,
  type FriendRequestRecord,
  type GroupDetailRecord,
  type GroupMemberRecord,
  type GroupRecord,
  type MediaDownloadGrant,
  type MediaTypeName,
  type MediaUploadInput,
  type MediaVariantName,
  type MessageMutationRecord,
  type MessageMutationSyncCursor,
  type MessageMutationSyncResult,
  type MessageRecord,
  type OnlineDeviceRecord,
  type PendingSendStatusItem,
  type PendingSendStatusResult,
  PlatformType,
  type ReadSnapshot,
  type ReadSnapshotPageResult,
} from "../types/im.js";
import { decodeMessageContentPayload } from "../utils/encoding.js";
import { deriveTargetFromConversationId } from "../utils/conversation.js";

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

export interface MediaUploadPlanResponse {
  mediaId: string;
  uploadId: string;
  uploadMode: "PUT" | "MULTIPART";
  uploadUrl?: string;
  httpMethod?: string;
  headers?: Record<string, string>;
  partSize?: number;
  totalParts?: number;
  expiresAtMs: number;
}

export interface MediaUploadPartGrantResponse {
  partNumber: number;
  uploadUrl: string;
  httpMethod?: string;
  headers?: Record<string, string>;
  expiresAtMs: number;
}

export interface MediaCompleteUploadResponse {
  media: {
    mediaId: string;
    ownerId: string;
    mediaType: string;
    fileName?: string;
    mimeType: string;
    fileSize: number;
    checksum?: string;
    width?: number;
    height?: number;
    durationMs?: number;
    status: string;
    createdAt: number;
    updatedAt: number;
  };
  attachmentToken?: string;
  attachmentTokenExpiresAtMs?: number;
}

export interface HttpFieldError {
  field: string;
  code: string;
}

export interface HttpApiErrorOptions {
  code?: number;
  errorName?: string;
  action?: ErrorActionName;
  requestId?: string;
  retryAfterSeconds?: number;
  fieldErrors?: HttpFieldError[];
}

export class HttpApiError extends Error {
  readonly status: number;
  readonly code: number;
  readonly errorName: string;
  readonly action: ErrorActionName;
  readonly requestId: string;
  readonly retryAfterSeconds?: number;
  readonly fieldErrors?: HttpFieldError[];

  constructor(status: number, message: string, options: HttpApiErrorOptions = {}) {
    super(message || `HTTP ${status}`);
    this.name = "HttpApiError";
    this.status = status;
    const code =
      typeof options.code === "number" && Number.isInteger(options.code) ? options.code : 0;
    this.code = code;
    const spec = code !== 0 ? lookupErrorSpec(code) : undefined;
    this.errorName = options.errorName ?? spec?.name ?? "";
    this.action = options.action ?? (code !== 0 ? getErrorAction(code) : ErrorAction.UNKNOWN);
    this.requestId = options.requestId ?? "";
    this.retryAfterSeconds = options.retryAfterSeconds;
    this.fieldErrors = options.fieldErrors;
  }
}

export interface CheeseHttpClientOptions {
  /** 可选自定义 fetch 实现，用于 Node.js 自定义 Agent、代理或单测注入。 */
  fetch?: FetchLike;
}

/**
 * CheeseIM HTTP 控制面客户端。
 * 所有路径与 JSON 字段严格对齐 server/services/postdesk/controller/*。
 */
export class CheeseHttpClient {
  private baseUrl: string;
  private readonly customFetch?: FetchLike;

  constructor(baseUrl = "", options: CheeseHttpClientOptions = {}) {
    this.baseUrl = baseUrl.replace(/\/+$/, "");
    this.customFetch = options.fetch;
  }

  private getFetch(): FetchLike {
    const fn = this.customFetch ?? globalThis.fetch;
    if (typeof fn !== "function") {
      throw new Error("当前运行时未提供全局 fetch，请通过 options.fetch 注入实现");
    }
    return fn;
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

  async listOnlineDevices(token: string): Promise<OnlineDeviceRecord[]> {
    const raw = await this.requestJson<OnlineDeviceRecord[]>("GET", "/api/auth/devices", token);
    return (raw ?? []).map((item) => ({
      deviceId: item.deviceId ?? "",
      sessionId: item.sessionId ?? "",
      platformId: Number(item.platformId ?? 0),
      platformName: item.platformName || "Unknown",
      gatewayNode: item.gatewayNode ?? "",
      connectedAt: Number(item.connectedAt ?? 0),
      lastActiveTime: Number(item.lastActiveTime ?? 0),
      current: Boolean(item.current),
    }));
  }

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

  async getConversationReadSnapshots(
    token: string,
    conversationIds?: string[],
  ): Promise<ReadSnapshot[]> {
    const query = buildConversationIdsQuery(conversationIds);
    const raw = await this.requestJson<RawReadSnapshot[]>(
      "GET",
      `/api/im/conversations/read-snapshots${query}`,
      token,
    );
    return (raw ?? []).map(mapReadSnapshot);
  }

  async getConversationReadSnapshotsPage(
    token: string,
    params: { conversationIds?: string[]; cursor?: string; limit?: number } = {},
  ): Promise<ReadSnapshotPageResult> {
    const search = new URLSearchParams();
    for (const id of params.conversationIds ?? []) {
      const clean = id.trim();
      if (clean) search.append("conversationIds", clean);
    }
    if (params.cursor) {
      search.set("cursor", params.cursor);
    }
    if (typeof params.limit === "number" && params.limit > 0) {
      search.set("limit", String(params.limit));
    }
    const qs = search.toString();
    const raw = await this.requestJson<{
      items?: RawReadSnapshot[];
      nextCursor?: string;
      hasMore?: boolean;
    }>(
      "GET",
      `/api/im/conversations/read-snapshots/page${qs ? `?${qs}` : ""}`,
      token,
    );
    return {
      items: (raw?.items ?? []).map(mapReadSnapshot),
      nextCursor: raw?.nextCursor ?? "",
      hasMore: Boolean(raw?.hasMore),
    };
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

  async syncConversationMutations(
    token: string,
    conversationId: string,
    cursor: MessageMutationSyncCursor = { afterCreatedAt: 0, afterMutationId: "" },
    limit = 100,
  ): Promise<MessageMutationSyncResult> {
    const params = new URLSearchParams({
      afterCreatedAt: String(cursor.afterCreatedAt || 0),
      limit: String(limit > 0 ? limit : 100),
    });
    if (cursor.afterMutationId) {
      params.set("afterMutationId", cursor.afterMutationId);
    }
    const raw = await this.requestJson<{
      mutations?: MessageMutationRecord[];
      nextCreatedAt?: number;
      nextMutationId?: string;
      hasMore?: boolean;
    }>(
      "GET",
      `/api/im/conversations/${encodeURIComponent(conversationId)}/mutations?${params.toString()}`,
      token,
    );
    return {
      mutations: (raw?.mutations ?? []).map((item) => ({
        mutationId: item.mutationId ?? "",
        conversationId: item.conversationId ?? conversationId,
        serverMsgId: item.serverMsgId ?? "",
        operatorUserId: item.operatorUserId ?? "",
        operatorName: item.operatorName ?? "",
        targetSenderId: item.targetSenderId ?? "",
        targetSenderName: item.targetSenderName ?? "",
        revokedAt: Number(item.revokedAt ?? 0),
        mutationVersion: Number(item.mutationVersion ?? 0),
        reason: item.reason,
      })),
      nextCreatedAt: Number(raw?.nextCreatedAt ?? cursor.afterCreatedAt ?? 0),
      nextMutationId: raw?.nextMutationId ?? cursor.afterMutationId ?? "",
      hasMore: Boolean(raw?.hasMore),
    };
  }

  async checkPendingSendStatus(
    token: string,
    conversationId: string,
    clientMsgIds: string[],
  ): Promise<PendingSendStatusResult> {
    const raw = await this.requestJson<{
      conversationId?: string;
      items?: PendingSendStatusItem[];
    }>(
      "POST",
      `/api/im/conversations/${encodeURIComponent(conversationId)}/send-status`,
      token,
      { clientMsgIds },
    );
    return {
      conversationId: raw?.conversationId ?? conversationId,
      items: (raw?.items ?? []).map((item) => ({
        clientMsgId: item.clientMsgId ?? "",
        status: item.status,
        serverMsgId: item.serverMsgId ?? "",
        seq: Number(item.seq ?? 0),
        errorCode: Number(item.errorCode ?? 0),
        rejectedAt: Number(item.rejectedAt ?? 0),
      })),
    };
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
          } else if (item.type === ControlEventType.MESSAGE_SEND_REJECTED) {
            ev.sendRejected = {
              conversationId: String(parsed.conversationId ?? item.conversationId ?? ""),
              serverMsgId: String(parsed.serverMsgId ?? ""),
              clientMsgId: String(parsed.clientMsgId ?? ""),
              senderId: String(parsed.senderId ?? ""),
              code: Number(parsed.code ?? 0),
              permission: typeof parsed.permission === "string" ? parsed.permission : undefined,
              reason: typeof parsed.reason === "string" ? parsed.reason : undefined,
              rejectedAt: Number(parsed.rejectedAt ?? item.createdAt),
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
      Array<{ friendId?: string; remark?: string; avatarUrl?: string; pinned?: boolean; createdAt?: number }>
    >("GET", "/api/im/friends", token);
    return (raw ?? []).map((f) => ({
      userId: f.friendId ?? "",
      displayName: f.remark || f.friendId || "",
      avatarUrl: f.avatarUrl || undefined,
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

  async createGroup(
    token: string,
    payload: { groupName: string; memberUserIds: string[]; introduction?: string; avatarUrl?: string },
  ): Promise<GroupDetailRecord> {
    const cleanMembers = Array.from(
      new Set(payload.memberUserIds.map((id) => id.trim()).filter(Boolean)),
    );
    return this.requestJson<GroupDetailRecord>("POST", "/api/im/groups", token, {
      groupName: payload.groupName.trim(),
      memberUserIds: cleanMembers,
      introduction: payload.introduction,
      avatarUrl: payload.avatarUrl,
    });
  }

  async getGroupDetail(token: string, groupId: string): Promise<GroupDetailRecord> {
    return this.requestJson<GroupDetailRecord>(
      "GET",
      `/api/im/groups/${encodeURIComponent(groupId.trim())}`,
      token,
    );
  }

  async updateGroupInfo(
    token: string,
    groupId: string,
    patch: { groupName?: string; notification?: string; introduction?: string; avatarUrl?: string },
  ): Promise<GroupDetailRecord> {
    return this.requestJson<GroupDetailRecord>(
      "PUT",
      `/api/im/groups/${encodeURIComponent(groupId.trim())}`,
      token,
      patch,
    );
  }

  async listGroupMembers(token: string, groupId: string): Promise<GroupMemberRecord[]> {
    const raw = await this.requestJson<GroupMemberRecord[]>(
      "GET",
      `/api/im/groups/${encodeURIComponent(groupId.trim())}/members`,
      token,
    );
    return raw ?? [];
  }

  async inviteGroupMembers(token: string, groupId: string, userIds: string[]): Promise<void> {
    const clean = userIds.map((u) => u.trim()).filter(Boolean);
    if (!groupId.trim() || clean.length === 0) throw new Error("群 ID 与成员列表不能为空");
    await this.requestJson(
      "POST",
      `/api/im/groups/${encodeURIComponent(groupId.trim())}/members`,
      token,
      { userIds: clean },
    );
  }

  async removeGroupMembers(token: string, groupId: string, userIds: string[]): Promise<void> {
    const clean = userIds.map((u) => u.trim()).filter(Boolean);
    if (!groupId.trim() || clean.length === 0) throw new Error("群 ID 与成员列表不能为空");
    await this.requestJson(
      "POST",
      `/api/im/groups/${encodeURIComponent(groupId.trim())}/members/remove`,
      token,
      { userIds: clean },
    );
  }

  async leaveGroup(token: string, groupId: string): Promise<void> {
    if (!groupId.trim()) throw new Error("群 ID 不能为空");
    await this.requestJson(
      "POST",
      `/api/im/groups/${encodeURIComponent(groupId.trim())}/leave`,
      token,
      {},
    );
  }

  async dismissGroup(token: string, groupId: string): Promise<void> {
    if (!groupId.trim()) throw new Error("群 ID 不能为空");
    await this.requestJson(
      "POST",
      `/api/im/groups/${encodeURIComponent(groupId.trim())}/dismiss`,
      token,
      {},
    );
  }

  async updateGroupMemberRole(
    token: string,
    groupId: string,
    userId: string,
    roleLevel: number,
  ): Promise<void> {
    await this.requestJson(
      "PUT",
      `/api/im/groups/${encodeURIComponent(groupId.trim())}/members/${encodeURIComponent(userId.trim())}/role`,
      token,
      { roleLevel },
    );
  }

  async muteGroupMember(
    token: string,
    groupId: string,
    userId: string,
    muteSeconds: number,
  ): Promise<void> {
    await this.requestJson(
      "PUT",
      `/api/im/groups/${encodeURIComponent(groupId.trim())}/members/${encodeURIComponent(userId.trim())}/mute`,
      token,
      { muteSeconds },
    );
  }

  async transferGroupOwner(token: string, groupId: string, newOwnerUserId: string): Promise<void> {
    await this.requestJson(
      "POST",
      `/api/im/groups/${encodeURIComponent(groupId.trim())}/transfer-owner`,
      token,
      { newOwnerUserId: newOwnerUserId.trim() },
    );
  }

  async updateMyGroupNickname(token: string, groupId: string, nickname: string): Promise<void> {
    await this.requestJson(
      "PUT",
      `/api/im/groups/${encodeURIComponent(groupId.trim())}/me/nickname`,
      token,
      { nickname: nickname.trim() },
    );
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

  async updateMyProfile(
    token: string,
    patch: { nickname?: string; avatarUrl?: string },
  ): Promise<{ userId: string; nickname: string; avatarUrl: string }> {
    const raw = await this.requestJson<{ userId?: string; nickname?: string; avatarUrl?: string }>(
      "PUT",
      "/api/im/user/profile",
      token,
      patch,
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

  // ==================== 富媒体对象存储控制面与直传 ====================

  resolveMediaUrl(rawUrl?: string): string {
    const trimmed = (rawUrl || "").trim();
    if (!trimmed || /^https?:\/\//i.test(trimmed)) {
      return trimmed;
    }
    return trimmed.startsWith("/") ? `${this.baseUrl}${trimmed}` : `${this.baseUrl}/${trimmed}`;
  }

  async createMediaUpload(
    token: string,
    payload: {
      mediaType: MediaTypeName;
      fileName?: string;
      mimeType?: string;
      fileSize: number;
      checksum?: string;
      width?: number;
      height?: number;
      durationMs?: number;
    },
    idempotencyKey?: string,
  ): Promise<MediaUploadPlanResponse> {
    const extraHeaders: Record<string, string> = {};
    if (idempotencyKey) {
      extraHeaders["Idempotency-Key"] = idempotencyKey;
    }
    return this.requestJson<MediaUploadPlanResponse>(
      "POST",
      "/api/im/media/uploads",
      token,
      payload,
      extraHeaders,
    );
  }

  async createMediaUploadPartGrants(
    token: string,
    uploadId: string,
    partNumbers: number[],
  ): Promise<MediaUploadPartGrantResponse[]> {
    return this.requestJson<MediaUploadPartGrantResponse[]>(
      "POST",
      `/api/im/media/uploads/${encodeURIComponent(uploadId)}/parts`,
      token,
      { partNumbers },
    );
  }

  async completeMediaUpload(
    token: string,
    uploadId: string,
    parts: Array<{ partNumber: number; etag: string }> = [],
  ): Promise<MediaCompleteUploadResponse> {
    return this.requestJson<MediaCompleteUploadResponse>(
      "POST",
      `/api/im/media/uploads/${encodeURIComponent(uploadId)}/complete`,
      token,
      parts.length > 0 ? { parts } : {},
    );
  }

  async abortMediaUpload(token: string, uploadId: string): Promise<void> {
    await this.requestJson<void>(
      "DELETE",
      `/api/im/media/uploads/${encodeURIComponent(uploadId)}`,
      token,
    );
  }

  async createMediaDownloadGrant(
    token: string,
    mediaId: string,
    variant: MediaVariantName = "original",
  ): Promise<MediaDownloadGrant> {
    const query =
      variant && variant !== "original" ? `?variant=${encodeURIComponent(variant)}` : "";
    const grant = await this.requestJson<MediaDownloadGrant>(
      "GET",
      `/api/im/media/${encodeURIComponent(mediaId)}/download${query}`,
      token,
    );
    return {
      ...grant,
      downloadUrl: grant.downloadUrl ? this.resolveMediaUrl(grant.downloadUrl) : grant.downloadUrl,
    };
  }

  async createMediaDownloadGrants(
    token: string,
    mediaIds: string[],
    variant: MediaVariantName = "original",
  ): Promise<MediaDownloadGrant[]> {
    const body: Record<string, unknown> = { mediaIds };
    if (variant && variant !== "original") {
      body.variant = variant;
    }
    const grants = await this.requestJson<MediaDownloadGrant[]>(
      "POST",
      "/api/im/media/download-urls",
      token,
      body,
    );
    return (grants ?? []).map((g) => ({
      ...g,
      downloadUrl: g.downloadUrl ? this.resolveMediaUrl(g.downloadUrl) : g.downloadUrl,
    }));
  }

  /**
   * 客户端直传完整编排：创建上传计划 -> 单次 PUT 或分片 Multipart 直传对象存储 -> 幂等完成上传。
   */
  async uploadMediaFile(
    token: string,
    file: MediaUploadInput,
    mediaType: MediaTypeName,
    dimensions?: { width?: number; height?: number; durationMs?: number },
  ): Promise<MediaCompleteUploadResponse> {
    if (!file || file.size <= 0) {
      throw new Error("不能上传空文件");
    }
    const idempotencyKey = `web-med-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
    const plan = await this.createMediaUpload(
      token,
      {
        mediaType,
        fileName: file.name || "attachment",
        mimeType: file.type || "application/octet-stream",
        fileSize: file.size,
        width: dimensions?.width,
        height: dimensions?.height,
        durationMs: dimensions?.durationMs,
      },
      idempotencyKey,
    );

    try {
      const completedParts: Array<{ partNumber: number; etag: string }> = [];
      if (plan.uploadMode === "MULTIPART") {
        const partSize = plan.partSize || 8 * 1024 * 1024;
        const totalParts = plan.totalParts || Math.ceil(file.size / partSize);
        const maxConcurrency = 4;
        // 按每批 20 片滚动申请签名并并发上传，避免大文件（如 10GB）提前签发 URL 过期。
        for (let start = 1; start <= totalParts; start += 20) {
          const end = Math.min(totalParts, start + 19);
          const partNumbers: number[] = [];
          for (let n = start; n <= end; n++) {
            partNumbers.push(n);
          }
          const batchGrants = await this.createMediaUploadPartGrants(token, plan.uploadId, partNumbers);
          let cursor = 0;
          const worker = async () => {
            while (cursor < batchGrants.length) {
              const idx = cursor++;
              const grant = batchGrants[idx];
              const offset = (grant.partNumber - 1) * partSize;
              const chunk = file.slice(offset, Math.min(file.size, offset + partSize));
              const etag = await this.uploadBlobToSignedUrl(
                grant.httpMethod || "PUT",
                grant.uploadUrl,
                grant.headers,
                chunk,
              );
              completedParts.push({ partNumber: grant.partNumber, etag });
            }
          };
          await Promise.all(
            Array.from({ length: Math.min(maxConcurrency, batchGrants.length) }, () => worker()),
          );
        }
        completedParts.sort((a, b) => a.partNumber - b.partNumber);
      } else {
        if (!plan.uploadUrl) {
          throw new Error("服务端未返回上传地址");
        }
        await this.uploadBlobToSignedUrl(
          plan.httpMethod || "PUT",
          plan.uploadUrl,
          plan.headers,
          file,
        );
      }
      return await this.completeMediaUpload(token, plan.uploadId, completedParts);
    } catch (err) {
      await this.abortMediaUpload(token, plan.uploadId).catch(() => {});
      throw err;
    }
  }

  private async uploadBlobToSignedUrl(
    method: string,
    rawUrl: string,
    signedHeaders: Record<string, string> | undefined,
    body: Blob,
  ): Promise<string> {
    const headers = new Headers();
    if (signedHeaders) {
      for (const [k, v] of Object.entries(signedHeaders)) {
        const lower = k.toLowerCase();
        if (lower === "host" || lower === "content-length") {
          continue;
        }
        headers.set(k, v);
      }
    }
    const resp = await this.getFetch()(this.resolveMediaUrl(rawUrl), {
      method: method || "PUT",
      headers,
      body,
    });
    if (!resp.ok) {
      throw new HttpApiError(resp.status, `Object storage upload failed (HTTP ${resp.status})`, {
        code: 0,
        action: ErrorAction.UNKNOWN,
        requestId: resp.headers?.get?.("X-Request-Id")?.trim() || "",
      });
    }
    const rawEtag = resp.headers.get("ETag") || resp.headers.get("etag") || "";
    return rawEtag.replace(/^"+|"+$/g, "");
  }

  private async requestServerApi<T = unknown>(
    serverApiSecret: string,
    path: string,
    body: unknown,
  ): Promise<T> {
    const resp = await this.getFetch()(`${this.baseUrl}${path}`, {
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
    extraHeaders?: Record<string, string>,
  ): Promise<T> {
    const headers: Record<string, string> = {
      "Content-Type": "application/json",
    };
    if (token) {
      headers.Authorization = `Bearer ${token}`;
    }
    if (extraHeaders) {
      Object.assign(headers, extraHeaders);
    }
    const resp = await this.getFetch()(`${this.baseUrl}${path}`, {
      method,
      headers,
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    return this.handleResponse<T>(resp);
  }

  private async handleResponse<T>(resp: Response): Promise<T> {
    if (!resp.ok) {
      throw await parsePlatformHttpError(resp);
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

const MAX_ERROR_BODY_CHARS = 64 * 1024;

function parseRetryAfterHeader(raw: string | null): number | undefined {
  if (!raw) return undefined;
  const trimmed = raw.trim();
  if (!/^\d+$/.test(trimmed)) return undefined;
  const secs = Number(trimmed);
  return Number.isFinite(secs) && secs > 0 ? secs : undefined;
}

async function parsePlatformHttpError(resp: Response): Promise<HttpApiError> {
  const headerRequestId = resp.headers?.get?.("X-Request-Id")?.trim() || "";
  const retryAfterSeconds = parseRetryAfterHeader(resp.headers?.get?.("Retry-After") ?? null);

  let text = "";
  try {
    text = await resp.text();
  } catch {
    return new HttpApiError(resp.status, `HTTP ${resp.status}`, {
      code: 0,
      action: ErrorAction.UNKNOWN,
      requestId: headerRequestId,
      retryAfterSeconds,
    });
  }

  const trimmed = text.trim();
  if (!trimmed || trimmed.length > MAX_ERROR_BODY_CHARS) {
    return new HttpApiError(resp.status, `HTTP ${resp.status}`, {
      code: 0,
      action: ErrorAction.UNKNOWN,
      requestId: headerRequestId,
      retryAfterSeconds,
    });
  }

  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch {
    // 非 JSON 代理错误（如 HTML 错误页）禁止透传原始响应体文案。
    return new HttpApiError(resp.status, `HTTP ${resp.status}`, {
      code: 0,
      action: ErrorAction.UNKNOWN,
      requestId: headerRequestId,
      retryAfterSeconds,
    });
  }

  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return new HttpApiError(resp.status, `HTTP ${resp.status}`, {
      code: 0,
      action: ErrorAction.UNKNOWN,
      requestId: headerRequestId,
      retryAfterSeconds,
    });
  }

  const obj = parsed as Record<string, unknown>;
  const code = typeof obj.code === "number" && Number.isInteger(obj.code) ? obj.code : 0;
  if (code === 0) {
    return new HttpApiError(resp.status, `HTTP ${resp.status}`, {
      code: 0,
      action: ErrorAction.UNKNOWN,
      requestId: headerRequestId,
      retryAfterSeconds,
    });
  }

  const requestId =
    typeof obj.requestId === "string" && obj.requestId.trim()
      ? obj.requestId.trim()
      : headerRequestId;
  const message = typeof obj.message === "string" ? obj.message : "";
  const fieldErrors = Array.isArray(obj.fieldErrors)
    ? obj.fieldErrors
        .filter(
          (item): item is Record<string, unknown> =>
            Boolean(item) && typeof item === "object" && !Array.isArray(item),
        )
        .map((item) => ({
          field: typeof item.field === "string" ? item.field : "",
          code: typeof item.code === "string" ? item.code : "",
        }))
    : undefined;

  return new HttpApiError(resp.status, message || `HTTP ${resp.status}`, {
    code,
    requestId,
    retryAfterSeconds,
    fieldErrors: fieldErrors && fieldErrors.length > 0 ? fieldErrors : undefined,
  });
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
  avatarUrl?: string;
  lastMessagePreview?: string;
  lastMessageTime?: number;
  notification?: boolean;
  updatedAt?: number;
}

interface RawReadSnapshot {
  conversationId?: string;
  readSeq?: number;
  maxSeq?: number;
  unreadCount?: number;
  peerDeliveredSeq?: number;
  peerReadSeq?: number;
}

function buildConversationIdsQuery(conversationIds?: string[]): string {
  if (!conversationIds || conversationIds.length === 0) return "";
  const search = new URLSearchParams();
  for (const id of conversationIds) {
    const clean = id.trim();
    if (clean) search.append("conversationIds", clean);
  }
  const qs = search.toString();
  return qs ? `?${qs}` : "";
}

function mapReadSnapshot(raw: RawReadSnapshot): ReadSnapshot {
  return {
    conversationId: raw.conversationId ?? "",
    readSeq: raw.readSeq ?? 0,
    maxSeq: raw.maxSeq ?? 0,
    unreadCount: raw.unreadCount ?? 0,
    peerDeliveredSeq: raw.peerDeliveredSeq ?? 0,
    peerReadSeq: raw.peerReadSeq ?? 0,
  };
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
    avatarUrl: raw.avatarUrl || undefined,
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
