import { afterEach, describe, expect, it, vi } from "vitest";
import {
  ChatType,
  CommandType,
  ContentType,
  ErrorCode,
  MessageStatus,
  PlatformType,
  type ConversationRecord,
  type EndpointConfig,
  type MessageRecord,
  type MessageSendRejectedPayload,
  type SessionState,
  type WebSocketLike,
} from "../types/im.js";
import { encodeUtf8 } from "../utils/encoding.js";
import { MemoryUserCacheStore } from "./cache.js";
import { CheeseSyncEngine, mergeConversationMessages, sortConversations } from "./syncEngine.js";
import {
  decodeProtoMessage,
  encodeServerEnvelopeForTest,
  type ProtoMessagePayload,
} from "../protocol/protoCodec.js";
import { WsCommandError } from "../protocol/wsClient.js";

const defaultEndpoints: EndpointConfig = {
  apiBaseUrl: "",
  wsUrl: "",
  serverApiSecret: "",
};

function makeConv(id: string, lastMessageTime: number, pinned = false): ConversationRecord {
  return {
    conversationId: id,
    conversationType: ChatType.PRIVATE,
    targetId: id,
    kind: "direct",
    title: id,
    subtitle: "",
    lastMessagePreview: "",
    lastMessageTime,
    unreadCount: 0,
    pinned,
    receiveOpt: 0,
    notification: false,
    readSeq: 0,
    maxSeq: 0,
    peerReadSeq: 0,
    peerDeliveredSeq: 0,
    updatedAt: lastMessageTime,
  };
}

function makeMsg(overrides: Partial<MessageRecord>): MessageRecord {
  return {
    localId: overrides.localId ?? "local-1",
    conversationId: "s:u1:u2",
    seq: 0,
    clientMsgId: "c-1",
    serverMsgId: "",
    senderId: "u1",
    senderName: "u1",
    receiverId: "u2",
    groupId: "",
    contentType: ContentType.TEXT,
    chatType: ChatType.PRIVATE,
    text: "hello",
    sendTime: 1000,
    createTime: 1000,
    status: MessageStatus.CREATED,
    deliveryState: "sending",
    revoked: false,
    ...overrides,
  };
}

describe("syncEngine reconciliation", () => {
  it("sorts pinned conversations ahead of regular ones by lastMessageTime desc", () => {
    const sorted = sortConversations([
      makeConv("c-old", 1000, false),
      makeConv("c-new", 3000, false),
      makeConv("c-pin", 500, true),
    ]);
    expect(sorted.map((c) => c.conversationId)).toEqual(["c-pin", "c-new", "c-old"]);
  });

  it("merges optimistic send with server message and upgrades delivery/read state", () => {
    const optimistic = makeMsg({
      localId: "c-1",
      clientMsgId: "c-1",
      seq: 0,
      deliveryState: "sending",
    });

    const serverCopy = makeMsg({
      localId: "srv-1",
      clientMsgId: "c-1",
      serverMsgId: "srv-1",
      seq: 10,
      deliveryState: "broker_accepted",
    });

    const merged1 = mergeConversationMessages([optimistic], [serverCopy], "u1", 10, 0);
    expect(merged1).toHaveLength(1);
    expect(merged1[0].serverMsgId).toBe("srv-1");
    expect(merged1[0].seq).toBe(10);
    expect(merged1[0].deliveryState).toBe("delivered");

    const merged2 = mergeConversationMessages(merged1, [], "u1", 10, 10);
    expect(merged2[0].deliveryState).toBe("read");
  });

  it("applies revoke and read control events cleanly", () => {
    const updates: Record<string, MessageRecord[]> = {};
    const engine = new CheeseSyncEngine(defaultEndpoints, {
      onMessagesChanged: (convId, list) => {
        updates[convId] = list;
      },
    });

    // 通过 ensureConversationRecord 与模拟事件校验撤回 tombstone
    engine.ensureConversationRecord("s:u1:u2", "u2");
    (engine as unknown as { session: { userId: string } }).session = { userId: "u1" };

    engine.handleIncomingWsMessage({
      clientMsgId: "c-9",
      serverMsgId: "srv-9",
      senderId: "u1",
      receiverId: "u2",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.TEXT,
      content: new TextEncoder().encode("待撤回消息"),
      sendTime: 2000,
      seq: 9,
    });

    expect(updates["s:u1:u2"]).toHaveLength(1);
    expect(updates["s:u1:u2"][0].text).toBe("待撤回消息");

    (engine as unknown as {
      handleRevokeNotify: (payload: {
        conversationId: string;
        serverMsgId: string;
        operatorUserId: string;
        operatorName: string;
        targetSenderId: string;
        targetSenderName: string;
        revokedAt: number;
        mutationVersion: number;
      }) => void;
    }).handleRevokeNotify({
      conversationId: "s:u1:u2",
      serverMsgId: "srv-9",
      operatorUserId: "u1",
      operatorName: "u1",
      targetSenderId: "u1",
      targetSenderName: "u1",
      revokedAt: 2100,
      mutationVersion: 1,
    });

    expect(updates["s:u1:u2"][0].revoked).toBe(true);
    expect(updates["s:u1:u2"][0].text).toBe("");
  });

  it("ignores friend/system notification payloads instead of leaking JSON into direct chat", () => {
    const updates: Record<string, MessageRecord[]> = {};
    const engine = new CheeseSyncEngine(defaultEndpoints, {
      onMessagesChanged: (convId, list) => {
        updates[convId] = list;
      },
    });
    (engine as unknown as { session: { userId: string; token: string } }).session = {
      userId: "13800138001",
      token: "t",
    };

    // 模拟服务端下发的好友通过系统通知（含 JSON 载荷与 contentType=202）
    engine.handleIncomingWsMessage({
      clientMsgId: "n-1",
      serverMsgId: "srv-n-1",
      senderId: "18770308466",
      receiverId: "13800138001",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.FRIEND_REQUEST_ACCEPTED,
      options: { notification: true },
      content: new TextEncoder().encode(
        '{"recipientUserId":"13800138001","actorUserId":"18770308466","peerUserId":"18770308466","occurredAt":1796622102439}',
      ),
      sendTime: 3000,
      seq: 1,
    });

    expect(updates["s:13800138001:18770308466"]).toBeUndefined();
    expect(engine.getConversations()).toHaveLength(0);
  });

  it("defers auto read receipts when conversation is not actively viewed", () => {
    let activelyViewed = false;
    const engine = new CheeseSyncEngine(defaultEndpoints, {
      isConversationActivelyViewed: () => activelyViewed,
    });
    engine.ensureConversationRecord("s:u1:u2", "u2");
    engine.setActiveConversation("s:u1:u2");
    (engine as unknown as { session: { userId: string; token: string } }).session = {
      userId: "u1",
      token: "t",
    };

    // 页面未处于当前聊天窗口时，收到对方消息应计入未读而不自动发已读
    engine.handleIncomingWsMessage({
      clientMsgId: "c-hidden-1",
      serverMsgId: "srv-hidden-1",
      senderId: "u2",
      receiverId: "u1",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.TEXT,
      content: new TextEncoder().encode("后台消息"),
      sendTime: 4000,
      seq: 5,
    });

    let conv = engine.getConversations().find((c) => c.conversationId === "s:u1:u2");
    expect(conv?.unreadCount).toBe(1);
    expect(conv?.readSeq).toBe(0);

    // 切回当前聊天界面并获得焦点后再收到新消息，则推进已读水位
    activelyViewed = true;
    engine.handleIncomingWsMessage({
      clientMsgId: "c-visible-2",
      serverMsgId: "srv-visible-2",
      senderId: "u2",
      receiverId: "u1",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.TEXT,
      content: new TextEncoder().encode("前台消息"),
      sendTime: 4100,
      seq: 6,
    });

    conv = engine.getConversations().find((c) => c.conversationId === "s:u1:u2");
    expect(conv?.readSeq).toBe(6);
    expect(conv?.unreadCount).toBe(0);
  });

  it("reconciles group titles, updated friend nicknames, and non-friend group sender nicknames", async () => {
    const engine = new CheeseSyncEngine(defaultEndpoints);
    (engine as unknown as { session: { userId: string; token: string; nickname: string } }).session = {
      userId: "13800138001",
      token: "t",
      nickname: "一号",
    };

    // 预置旧缓存单聊（旧昵称 用户8002）与刚创建的裸 ID 群聊
    engine.ensureConversationRecord("s:13800138001:13800138002", "用户8002");
    engine.ensureConversationRecord("g:g_demo", "g_demo");

    engine.http.listFriends = async () => [
      { userId: "13800138002", displayName: "小李", pinned: false, createdAt: 1 },
    ];
    engine.http.listIncomingFriendRequests = async () => [];
    engine.http.listOutgoingFriendRequests = async () => [];
    engine.http.listGroups = async () => [
      { groupId: "g_demo", groupName: "核心研发群", avatarUrl: "" },
    ];
    engine.http.getUserProfiles = async (_token, ids) =>
      ids.map((id) => ({
        userId: id,
        nickname: id === "13800138003" ? "王五" : id === "13800138002" ? "小李" : id,
        avatarUrl: "",
      }));

    // 收到非好友群成员的实时消息
    engine.handleIncomingWsMessage({
      clientMsgId: "g-msg-1",
      serverMsgId: "srv-g-1",
      senderId: "13800138003",
      groupId: "g_demo",
      chatType: ChatType.GROUP,
      contentType: ContentType.TEXT,
      content: new TextEncoder().encode("大家好"),
      sendTime: 5000,
      seq: 1,
    });

    await engine.refreshRoster();
    await new Promise((r) => setTimeout(r, 10));

    const convs = engine.getConversations();
    expect(convs.find((c) => c.conversationId === "s:13800138001:13800138002")?.title).toBe("小李");
    expect(convs.find((c) => c.conversationId === "g:g_demo")?.title).toBe("核心研发群");
    expect(engine.getMessages("g:g_demo")[0]?.senderName).toBe("王五");
  });

  it("handles real-time GROUP_DISMISSED notification, blocks further sends, and reconciles offline dismissal", async () => {
    const dismissedEvents: Array<{ groupId: string; groupName?: string }> = [];
    const engine = new CheeseSyncEngine(defaultEndpoints, {
      onGroupDismissed: (groupId, groupName) => {
        dismissedEvents.push({ groupId, groupName });
      },
    });
    (engine as unknown as { session: { userId: string; token: string; nickname: string; platformId: number } }).session = {
      userId: "u2",
      token: "t",
      nickname: "成员乙",
      platformId: 5,
    };

    engine.ensureConversationRecord("g:g_live", "实时解散测试群");
    engine.ensureConversationRecord("g:g_offline", "离线解散测试群");

    engine.http.listFriends = async () => [];
    engine.http.listIncomingFriendRequests = async () => [];
    engine.http.listOutgoingFriendRequests = async () => [];
    engine.http.listGroups = async () => [];

    // 1. 收到服务端推送的 GROUP_DISMISSED 实时通知
    engine.handleIncomingWsMessage({
      clientMsgId: "sys-dismiss-1",
      serverMsgId: "srv-dismiss-1",
      senderId: "system",
      receiverId: "u2",
      chatType: ChatType.NOTIFICATION,
      contentType: ContentType.GROUP_DISMISSED,
      content: new TextEncoder().encode(
        JSON.stringify({ groupId: "g_live", groupName: "实时解散测试群", occurredAt: 9000 }),
      ),
      attributes: {
        notificationType: "group_dismissed",
        groupId: "g_live",
        groupName: "实时解散测试群",
      },
      sendTime: 9000,
      seq: 1,
    });

    const liveConv = engine.getConversations().find((c) => c.conversationId === "g:g_live");
    expect(liveConv?.dismissed).toBe(true);
    expect(liveConv?.lastMessagePreview).toBe("该群聊已解散");
    expect(dismissedEvents).toEqual([{ groupId: "g_live", groupName: "实时解散测试群" }]);

    // 已解散群聊禁止继续发送消息
    await expect(engine.sendTextMessage("g:g_live", "还能发吗")).rejects.toThrow("该群聊已解散");

    // 2. refreshRoster 后，离线期间已解散且不在活跃群列表中的 g_offline 也会被标为 dismissed
    await engine.refreshRoster();
    const offlineConv = engine.getConversations().find((c) => c.conversationId === "g:g_offline");
    expect(offlineConv?.dismissed).toBe(true);
    expect(offlineConv?.lastMessagePreview).toBe("该群聊已解散");
  });

  it("marks group dismissed when send fails with GROUP_UNAVAILABLE code regardless of message text", async () => {
    const engine = new CheeseSyncEngine(defaultEndpoints);
    (engine as unknown as { session: { userId: string; token: string; nickname: string; platformId: number } }).session = {
      userId: "u2",
      token: "t",
      nickname: "成员乙",
      platformId: 5,
    };
    engine.http.listFriends = async () => [];
    engine.http.listIncomingFriendRequests = async () => [];
    engine.http.listOutgoingFriendRequests = async () => [];
    engine.http.listGroups = async () => [];

    engine.ensureConversationRecord("g:g_stale", "缓存旧群");
    (engine as unknown as { ws: { sendChatMessage: () => Promise<never> } }).ws.sendChatMessage = async () => {
      throw new WsCommandError(ErrorCode.GROUP_UNAVAILABLE, "unrelated english", "send-stale");
    };

    await expect(engine.sendTextMessage("g:g_stale", "hello")).rejects.toThrow("unrelated english");
    const staleConv = engine.getConversations().find((c) => c.conversationId === "g:g_stale");
    expect(staleConv?.dismissed).toBe(true);
    expect(staleConv?.lastMessagePreview).toBe("该群聊已解散");
  });

  it("handles 1004 REJECT without retry and 1901 BACKOFF with bounded idempotent retry preserving clientMsgId", async () => {
    const mutatedMessages = ["", "english text", "无关中文包含禁言字样"];

    // 1. 1004 MSG_SEND_FAILED: 立即停止自动重试（仅调用 1 次）且不保留失败草稿，不受文案影响
    for (const text of mutatedMessages) {
      const engine = new CheeseSyncEngine(
        defaultEndpoints,
        {},
        { sendBackoffMaxRetries: 2, sendBackoffBaseDelayMs: 0 },
      );
      (engine as unknown as { session: { userId: string; token: string; nickname: string; platformId: number } }).session = {
        userId: "u1",
        token: "t",
        nickname: "u1",
        platformId: 5,
      };
      engine.ensureConversationRecord("s:u1:u2", "u2");

      let calls = 0;
      (engine as unknown as { ws: { sendChatMessage: () => Promise<never> } }).ws.sendChatMessage = async () => {
        calls += 1;
        throw new WsCommandError(ErrorCode.MSG_SEND_FAILED, text, "send-1004");
      };

      await expect(engine.sendTextMessage("s:u1:u2", "hi")).rejects.toBeInstanceOf(WsCommandError);
      expect(calls).toBe(1);
      expect(engine.getMessages("s:u1:u2")).toHaveLength(0);
    }

    // 2. 1901 SERVICE_MAINTENANCE: 退避预算内沿用同一个 clientMsgId，预算耗尽后保留可重试消息（即使文案含“禁言”）
    for (const text of mutatedMessages) {
      const engine = new CheeseSyncEngine(
        defaultEndpoints,
        {},
        { sendBackoffMaxRetries: 2, sendBackoffBaseDelayMs: 0 },
      );
      (engine as unknown as { session: { userId: string; token: string; nickname: string; platformId: number } }).session = {
        userId: "u1",
        token: "t",
        nickname: "u1",
        platformId: 5,
      };
      engine.ensureConversationRecord("s:u1:u2", "u2");

      const seenClientMsgIds: string[] = [];
      (engine as unknown as { ws: { sendChatMessage: (msg: { clientMsgId?: string }) => Promise<unknown> } }).ws.sendChatMessage =
        async (msg) => {
          seenClientMsgIds.push(msg.clientMsgId ?? "");
          throw new WsCommandError(ErrorCode.SERVICE_MAINTENANCE, text, "send-1901");
        };

      await expect(engine.sendTextMessage("s:u1:u2", "maintenance msg")).rejects.toBeInstanceOf(WsCommandError);
      expect(seenClientMsgIds).toHaveLength(3);
      expect(new Set(seenClientMsgIds).size).toBe(1);

      const msgs = engine.getMessages("s:u1:u2");
      expect(msgs).toHaveLength(1);
      expect(msgs[0].deliveryState).toBe("failed");
      expect(msgs[0].clientMsgId).toBe(seenClientMsgIds[0]);

      // 恢复后手工调用 retryFailedMessage 仍沿用原 clientMsgId
      (engine as unknown as { ws: { sendChatMessage: (msg: { clientMsgId?: string }) => Promise<unknown> } }).ws.sendChatMessage =
        async (msg) => {
          seenClientMsgIds.push(msg.clientMsgId ?? "");
          return {
            serverMsgId: "srv-recovered",
            clientMsgId: msg.clientMsgId ?? "",
            sendTime: 123,
            acceptedAt: 124,
            acceptedState: 1,
          };
        };
      await engine.retryFailedMessage("s:u1:u2", msgs[0].clientMsgId);
      expect(new Set(seenClientMsgIds).size).toBe(1);
      expect(engine.getMessages("s:u1:u2")[0].deliveryState).toBe("broker_accepted");
    }

    // 3. 1006 / 1902 在幂等预算内自动恢复并保留原 clientMsgId
    const recoveringEngine = new CheeseSyncEngine(
      defaultEndpoints,
      {},
      { sendBackoffMaxRetries: 2, sendBackoffBaseDelayMs: 0 },
    );
    (recoveringEngine as unknown as { session: { userId: string; token: string; nickname: string; platformId: number } }).session = {
      userId: "u1",
      token: "t",
      nickname: "u1",
      platformId: 5,
    };
    recoveringEngine.ensureConversationRecord("s:u1:u2", "u2");
    const ids: string[] = [];
    let attempt = 0;
    (recoveringEngine as unknown as { ws: { sendChatMessage: (msg: { clientMsgId?: string }) => Promise<unknown> } }).ws.sendChatMessage =
      async (msg) => {
        attempt += 1;
        ids.push(msg.clientMsgId ?? "");
        if (attempt === 1) {
          throw new WsCommandError(ErrorCode.RATE_LIMITED, "禁言无关文案", "send-1006");
        }
        return {
          serverMsgId: "srv-ok-1006",
          clientMsgId: msg.clientMsgId ?? "",
          sendTime: 200,
          acceptedAt: 201,
          acceptedState: 1,
        };
      };
    await recoveringEngine.sendTextMessage("s:u1:u2", "recover");
    expect(attempt).toBe(2);
    expect(new Set(ids).size).toBe(1);
    expect(recoveringEngine.getMessages("s:u1:u2")[0].deliveryState).toBe("broker_accepted");
  });

  it("removes optimistic bubble and restores preview when server rejects muted group send", async () => {
    const engine = new CheeseSyncEngine(defaultEndpoints);
    (engine as unknown as { session: { userId: string; token: string; nickname: string; platformId: number } }).session = {
      userId: "u2",
      token: "t",
      nickname: "成员乙",
      platformId: 5,
    };
    engine.ensureConversationRecord("g:g_mute", "测试群");
    engine.handleIncomingWsMessage({
      clientMsgId: "c-ok",
      serverMsgId: "srv-ok",
      senderId: "u1",
      groupId: "g_mute",
      chatType: ChatType.GROUP,
      contentType: ContentType.TEXT,
      content: new TextEncoder().encode("正常消息"),
      sendTime: 1000,
      seq: 1,
    });
    (engine as unknown as { ws: { sendChatMessage: () => Promise<never> } }).ws.sendChatMessage = async () => {
      throw new WsCommandError(1104, "发送者处于禁言状态", "send-1");
    };

    await expect(engine.sendTextMessage("g:g_mute", "禁言期间发送")).rejects.toThrow("发送者处于禁言状态");
    const msgs = engine.getMessages("g:g_mute");
    expect(msgs.map((m) => m.text)).toEqual(["正常消息"]);
    const conv = engine.getConversations().find((c) => c.conversationId === "g:g_mute");
    expect(conv?.lastMessagePreview).toBe("正常消息");
  });

  it("keeps earlier failed seq=0 message ahead of later confirmed seq>0 messages by sendTime", () => {
    const earlierFailed = makeMsg({
      localId: "c-fail",
      clientMsgId: "c-fail",
      seq: 0,
      text: "failed earlier",
      sendTime: 1000,
      deliveryState: "failed",
      status: MessageStatus.FAILED,
    });
    const laterOk = makeMsg({
      localId: "srv-3",
      clientMsgId: "c-ok",
      serverMsgId: "srv-3",
      seq: 3,
      text: "sent later",
      sendTime: 2000,
      deliveryState: "delivered",
      status: MessageStatus.DELIVERED,
    });

    const merged = mergeConversationMessages([earlierFailed], [laterOk], "u1", 0, 0);
    expect(merged.map((m) => m.text)).toEqual(["failed earlier", "sent later"]);
  });
});

class MockEngineWebSocket implements WebSocketLike {
  static instances: MockEngineWebSocket[] = [];
  binaryType = "arraybuffer";
  readyState = 1;
  readonly url: string;
  readonly sent: Uint8Array[] = [];
  closed = false;
  onopen: ((ev?: unknown) => void) | null = null;
  onmessage: ((ev: { data: unknown }) => void) | null = null;
  onerror: ((ev?: unknown) => void) | null = null;
  onclose: ((ev?: unknown) => void) | null = null;

  constructor(url: string) {
    this.url = url;
    MockEngineWebSocket.instances.push(this);
  }

  send(data: ArrayBufferLike | ArrayBufferView): void {
    const view = ArrayBuffer.isView(data)
      ? new Uint8Array(data.buffer, data.byteOffset, data.byteLength)
      : new Uint8Array(data);
    this.sent.push(view);
  }

  close(): void {
    this.closed = true;
    this.readyState = 3;
  }

  emitServerFrame(bytes: Uint8Array): void {
    this.onmessage?.({ data: bytes });
  }
}

interface DecodedClientFrame {
  command: number;
  requestId: string;
  authToken?: string;
  chatMessage?: ProtoMessagePayload;
}

function decodeClientFrame(bytes: Uint8Array): DecodedClientFrame {
  let pos = 0;
  const decoder = new TextDecoder();
  const readVarint = () => {
    let v = 0;
    let shift = 0;
    while (pos < bytes.length) {
      const b = bytes[pos++];
      v |= (b & 0x7f) << shift;
      if ((b & 0x80) === 0) return v;
      shift += 7;
    }
    throw new Error("Unexpected EOF");
  };

  let command = 0;
  let requestId = "";
  let authToken: string | undefined;
  let chatMessage: ProtoMessagePayload | undefined;

  while (pos < bytes.length) {
    const tag = readVarint();
    const field = tag >>> 3;
    const wire = tag & 0x07;
    if (wire === 0) {
      const val = readVarint();
      if (field === 1) command = val;
    } else if (wire === 2) {
      const len = readVarint();
      const slice = bytes.slice(pos, pos + len);
      pos += len;
      if (field === 2) {
        requestId = decoder.decode(slice);
      } else if (field === 10) {
        let subPos = 0;
        while (subPos < slice.length) {
          const subTag = slice[subPos++];
          const subField = subTag >>> 3;
          const subWire = subTag & 0x07;
          if (subWire === 2) {
            let subLen = 0;
            let sShift = 0;
            while (subPos < slice.length) {
              const b = slice[subPos++];
              subLen |= (b & 0x7f) << sShift;
              if ((b & 0x80) === 0) break;
              sShift += 7;
            }
            const subSlice = slice.slice(subPos, subPos + subLen);
            subPos += subLen;
            if (subField === 1) authToken = decoder.decode(subSlice);
          }
        }
      } else if (field === 11) {
        chatMessage = decodeProtoMessage(slice);
      }
    } else {
      break;
    }
  }
  return { command, requestId, authToken, chatMessage };
}

function makeOkFetchMock(): typeof fetch {
  return (async (input: RequestInfo | URL) => {
    const url = String(input);
    if (url.includes("/api/im/conversations/sync/incremental")) {
      return new Response(
        JSON.stringify({
          versionId: "v1",
          version: 1,
          idHash: 1,
          full: false,
          insert: [],
          update: [],
          delete: [],
        }),
        { status: 200 },
      );
    }
    if (url.includes("/api/im/user/settings")) {
      return new Response(JSON.stringify({ receiveOpt: 0 }), { status: 200 });
    }
    if (url.includes("/api/im/user/profile")) {
      return new Response(JSON.stringify({ userId: "", nickname: "", avatarUrl: "" }), {
        status: 200,
      });
    }
    return new Response(JSON.stringify([]), { status: 200 });
  }) as typeof fetch;
}

function makeSession(userId: string, token: string): SessionState {
  return {
    token,
    userId,
    deviceId: `dev-${userId}`,
    platformId: PlatformType.WEB,
    nickname: userId,
    loginMode: "token",
  };
}

describe("syncEngine send session isolation, reauthentication & media retry", () => {
  afterEach(() => {
    vi.useRealTimers();
    MockEngineWebSocket.instances = [];
  });

  it("cancels pending backoff retries when switching accounts so account B connection never sends A's message", async () => {
    vi.useFakeTimers();
    MockEngineWebSocket.instances = [];

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local", wsUrl: "ws://gw.local/ws" },
      {},
      {
        cacheStore: new MemoryUserCacheStore(),
        fetch: makeOkFetchMock(),
        webSocket: MockEngineWebSocket,
        sendBackoffMaxRetries: 2,
        sendBackoffBaseDelayMs: 500,
      },
    );

    // 1. 账号 A 登录并建连
    await engine.start(makeSession("user-A", "tok-A"));
    expect(MockEngineWebSocket.instances).toHaveLength(1);
    const wsA = MockEngineWebSocket.instances[0];
    wsA.onopen?.();
    wsA.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.AUTH,
        requestId: "auth-A",
        auth: { userId: "user-A", message: "ok" },
      }),
    );

    // 2. 账号 A 发送消息，首次遭遇 RATE_LIMITED (1006) 进入退避等待
    const sendPromiseA = engine.sendTextMessage("s:user-A:peer-1", "from A during backoff");
    const catchPromiseA = sendPromiseA.catch((e) => e);
    await Promise.resolve();
    const sentA = wsA.sent.map(decodeClientFrame).filter((f) => f.command === CommandType.CHAT_SEND);
    expect(sentA).toHaveLength(1);
    wsA.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.ERROR,
        requestId: sentA[0].requestId,
        error: { code: ErrorCode.RATE_LIMITED, message: "rate limited" },
      }),
    );
    await Promise.resolve();
    await Promise.resolve();

    // 3. 退避定时器等待期间切换到账号 B 并建立 B 的连接
    await engine.start(makeSession("user-B", "tok-B"));
    expect(MockEngineWebSocket.instances).toHaveLength(2);
    const wsB = MockEngineWebSocket.instances[1];
    wsB.onopen?.();
    wsB.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.AUTH,
        requestId: "auth-B",
        auth: { userId: "user-B", message: "ok" },
      }),
    );

    // 4. 推进假时钟越过所有退避间隔，验证 B 连接从未发出任何 CHAT_SEND 帧
    await vi.advanceTimersByTimeAsync(10_000);

    const errA = await catchPromiseA;
    expect(errA).toBeInstanceOf(WsCommandError);
    const sentB = wsB.sent.map(decodeClientFrame).filter((f) => f.command === CommandType.CHAT_SEND);
    expect(sentB).toHaveLength(0);
    expect(engine.getMessages("s:user-A:peer-1")).toHaveLength(0);

    // 5. 同理验证 B 收到 1901 后先 stop 再切换账号 C，C 的连接发送次数仍为 0
    const sendPromiseB = engine.sendTextMessage("s:user-B:peer-2", "from B during 1901 backoff");
    const catchPromiseB = sendPromiseB.catch((e) => e);
    await Promise.resolve();
    const sentB1 = wsB.sent.map(decodeClientFrame).filter((f) => f.command === CommandType.CHAT_SEND);
    expect(sentB1).toHaveLength(1);
    wsB.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.ERROR,
        requestId: sentB1[0].requestId,
        error: { code: ErrorCode.SERVICE_MAINTENANCE, message: "maintenance" },
      }),
    );
    await Promise.resolve();
    await Promise.resolve();

    await engine.stop();
    await engine.start(makeSession("user-C", "tok-C"));
    expect(MockEngineWebSocket.instances).toHaveLength(3);
    const wsC = MockEngineWebSocket.instances[2];
    wsC.onopen?.();
    wsC.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.AUTH,
        requestId: "auth-C",
        auth: { userId: "user-C", message: "ok" },
      }),
    );

    await vi.advanceTimersByTimeAsync(10_000);
    const errB = await catchPromiseB;
    expect(errB).toBeInstanceOf(WsCommandError);
    const sentC = wsC.sent.map(decodeClientFrame).filter((f) => f.command === CommandType.CHAT_SEND);
    expect(sentC).toHaveLength(0);

    await engine.stop();
  });

  it("coalesces concurrent TOKEN_INVALID (1003) recovery via onReauthenticate and reconnects without forceLogout", async () => {
    MockEngineWebSocket.instances = [];
    let resolveRefresh!: (token: string) => void;
    const refreshAuth = vi.fn(
      () =>
        new Promise<string>((resolve) => {
          resolveRefresh = resolve;
        }),
    );
    const onForceLogout = vi.fn();
    const onSessionRefreshed = vi.fn();

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local", wsUrl: "ws://gw.local/ws" },
      { onForceLogout, onSessionRefreshed },
      {
        cacheStore: new MemoryUserCacheStore(),
        fetch: makeOkFetchMock(),
        webSocket: MockEngineWebSocket,
        refreshAuth,
      },
    );

    await engine.start(makeSession("user-1", "expired-tok"));
    expect(MockEngineWebSocket.instances).toHaveLength(1);
    const ws1 = MockEngineWebSocket.instances[0];
    ws1.onopen?.();

    // 认证阶段收到 TOKEN_INVALID (1003)，触发单飞恢复
    ws1.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.ERROR,
        requestId: "auth-1",
        error: { code: ErrorCode.TOKEN_INVALID, message: "token expired" },
      }),
    );

    // 并发触发第二次恢复请求，应合并到同一次 refreshAuth 调用
    const concurrentReauth = engine.reauthenticate(
      new WsCommandError(ErrorCode.TOKEN_INVALID, "concurrent 1003", "req-2"),
    );
    expect(refreshAuth).toHaveBeenCalledTimes(1);

    resolveRefresh("fresh-tok-2");
    await expect(concurrentReauth).resolves.toBe(true);
    expect(refreshAuth).toHaveBeenCalledTimes(1);
    expect(onForceLogout).not.toHaveBeenCalled();
    expect(onSessionRefreshed).toHaveBeenCalledWith(
      expect.objectContaining({ userId: "user-1", token: "fresh-tok-2" }),
    );

    // 应使用新凭证建立新连接并完成认证
    expect(MockEngineWebSocket.instances).toHaveLength(2);
    const ws2 = MockEngineWebSocket.instances[1];
    ws2.onopen?.();
    const authFrame2 = ws2.sent.map(decodeClientFrame).find((f) => f.command === CommandType.AUTH);
    expect(authFrame2?.authToken).toBe("fresh-tok-2");

    ws2.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.AUTH,
        requestId: authFrame2?.requestId ?? "auth-2",
        auth: { userId: "user-1", message: "ok" },
      }),
    );
    expect(engine.getDiagnostics().connectionState).toBe("connected");
    expect(onForceLogout).not.toHaveBeenCalled();

    await engine.stop();
  });

  it("triggers onForceLogout when credential recovery fails or is unconfigured", async () => {
    MockEngineWebSocket.instances = [];
    const onForceLogout = vi.fn();
    const refreshAuth = vi.fn(async () => {
      throw new Error("refresh token expired");
    });

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local", wsUrl: "ws://gw.local/ws" },
      { onForceLogout },
      {
        cacheStore: new MemoryUserCacheStore(),
        fetch: makeOkFetchMock(),
        webSocket: MockEngineWebSocket,
        refreshAuth,
      },
    );

    await engine.start(makeSession("user-1", "expired-tok"));
    const ws1 = MockEngineWebSocket.instances[0];
    ws1.onopen?.();
    ws1.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.ERROR,
        requestId: "auth-1",
        error: { code: ErrorCode.TOKEN_INVALID, message: "token expired" },
      }),
    );

    await vi.waitFor(() => {
      expect(onForceLogout).toHaveBeenCalledTimes(1);
    });
    expect(refreshAuth).toHaveBeenCalledTimes(1);
    expect(engine.getDiagnostics().connectionState).toBe("disconnected");
    expect(MockEngineWebSocket.instances).toHaveLength(1);

    // 未配置 refreshAuth 时收到 1003 也直接触发 onForceLogout
    const unconfiguredForceLogout = vi.fn();
    const unconfiguredEngine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local", wsUrl: "ws://gw.local/ws" },
      { onForceLogout: unconfiguredForceLogout },
      {
        cacheStore: new MemoryUserCacheStore(),
        fetch: makeOkFetchMock(),
        webSocket: MockEngineWebSocket,
      },
    );
    await unconfiguredEngine.start(makeSession("user-2", "expired-tok-2"));
    const wsUnconf = MockEngineWebSocket.instances[1];
    wsUnconf.onopen?.();
    wsUnconf.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.ERROR,
        requestId: "auth-unconf",
        error: { code: ErrorCode.TOKEN_INVALID, message: "token expired" },
      }),
    );
    expect(unconfiguredForceLogout).toHaveBeenCalledTimes(1);
    await unconfiguredEngine.stop();
  });

  it("triggers onForceLogout directly without recovery on USER_BANNED (1010) or FORCE_LOGOUT", async () => {
    MockEngineWebSocket.instances = [];
    const onForceLogout = vi.fn();
    const refreshAuth = vi.fn(async () => "should-not-be-called");

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local", wsUrl: "ws://gw.local/ws" },
      { onForceLogout },
      {
        cacheStore: new MemoryUserCacheStore(),
        fetch: makeOkFetchMock(),
        webSocket: MockEngineWebSocket,
        refreshAuth,
      },
    );

    // 1. 认证阶段收到 USER_BANNED (1010) 永久拒绝
    await engine.start(makeSession("user-banned", "tok-1"));
    const ws1 = MockEngineWebSocket.instances[0];
    ws1.onopen?.();
    ws1.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.ERROR,
        requestId: "auth-ban",
        error: { code: ErrorCode.USER_BANNED, message: "account banned" },
      }),
    );

    expect(refreshAuth).not.toHaveBeenCalled();
    expect(onForceLogout).toHaveBeenCalledTimes(1);
    expect(onForceLogout).toHaveBeenLastCalledWith("account banned");
    expect(engine.getDiagnostics().connectionState).toBe("disconnected");

    // 2. 服务端主动下发 FORCE_LOGOUT
    await engine.start(makeSession("user-kicked", "tok-2"));
    const ws2 = MockEngineWebSocket.instances[1];
    ws2.onopen?.();
    ws2.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.AUTH,
        requestId: "auth-ok",
        auth: { userId: "user-kicked", message: "ok" },
      }),
    );
    ws2.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.FORCE_LOGOUT,
        requestId: "kick-1",
        forceLogout: {
          reason: "kicked by server",
          sessionId: "sess-1",
          deviceId: "dev-user-kicked",
          occurredAt: Date.now(),
        },
      }),
    );

    expect(refreshAuth).not.toHaveBeenCalled();
    expect(onForceLogout).toHaveBeenCalledTimes(2);
    expect(onForceLogout).toHaveBeenLastCalledWith("kicked by server");
  });

  it("keeps media attachmentToken out of persisted chat history while restoring it on manual retryFailedMessage", async () => {
    MockEngineWebSocket.instances = [];
    const cacheStore = new MemoryUserCacheStore();
    const secretAttachmentToken = "att-secret-token-xyz";

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local", wsUrl: "ws://gw.local/ws" },
      {},
      {
        cacheStore,
        fetch: makeOkFetchMock(),
        webSocket: MockEngineWebSocket,
        sendBackoffMaxRetries: 1,
        sendBackoffBaseDelayMs: 0,
      },
    );

    await engine.start(makeSession("user-media", "tok-media"));
    const ws = MockEngineWebSocket.instances[0];
    ws.onopen?.();
    ws.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.AUTH,
        requestId: "auth-media",
        auth: { userId: "user-media", message: "ok" },
      }),
    );

    engine.http.uploadMediaFile = async () => ({
      media: {
        mediaId: "media-001",
        ownerId: "user-media",
        mediaType: "IMAGE",
        fileName: "photo.png",
        mimeType: "image/png",
        fileSize: 1024,
        width: 800,
        height: 600,
        status: "COMPLETED",
        createdAt: 1000,
        updatedAt: 1000,
      },
      attachmentToken: secretAttachmentToken,
    });

    // 拦截 WS 发送：前 2 次（首次 + 1 次退避重试）返回 SERVICE_MAINTENANCE (1901)
    let sendCount = 0;
    const origSend = ws.send.bind(ws);
    ws.send = (data: ArrayBufferLike | ArrayBufferView) => {
      origSend(data);
      const view = ArrayBuffer.isView(data)
        ? new Uint8Array(data.buffer, data.byteOffset, data.byteLength)
        : new Uint8Array(data);
      const frame = decodeClientFrame(view);
      if (frame.command === CommandType.CHAT_SEND) {
        sendCount += 1;
        if (sendCount <= 2) {
          queueMicrotask(() => {
            ws.emitServerFrame(
              encodeServerEnvelopeForTest({
                command: CommandType.ERROR,
                requestId: frame.requestId,
                error: { code: ErrorCode.SERVICE_MAINTENANCE, message: "maintenance" },
              }),
            );
          });
        } else {
          queueMicrotask(() => {
            ws.emitServerFrame(
              encodeServerEnvelopeForTest({
                command: CommandType.CHAT_SEND_ACK,
                requestId: frame.requestId,
                chatSendAck: {
                  serverMsgId: "srv-media-1",
                  clientMsgId: frame.chatMessage?.clientMsgId ?? "",
                  sendTime: 2000,
                  acceptedAt: 2001,
                  acceptedState: 1,
                },
              }),
            );
          });
        }
      }
    };

    const blob = new Blob([new Uint8Array([1, 2, 3, 4])], { type: "image/png" }) as Blob & {
      name?: string;
    };
    blob.name = "photo.png";

    await expect(
      engine.sendMediaFile("s:user-media:peer-2", blob, "IMAGE", {
        serverMsgId: "srv-reply-0",
        preview: "reply preview",
      }),
    ).rejects.toMatchObject({
      code: ErrorCode.SERVICE_MAINTENANCE,
    });

    const failedMsgs = engine.getMessages("s:user-media:peer-2");
    expect(failedMsgs).toHaveLength(1);
    const failedMsg = failedMsgs[0];
    expect(failedMsg.deliveryState).toBe("failed");
    expect(failedMsg.attributes?.attachmentToken).toBeUndefined();
    expect(failedMsg.attributes).toEqual({
      replyToMsgId: "srv-reply-0",
      replyToPreview: "reply preview",
    });

    // 验证内存缓存快照与持久化存储中均不含 attachmentToken
    expect(JSON.stringify(engine.getAllCachedMessages())).not.toContain(secretAttachmentToken);
    const persistedBeforeRetry = await cacheStore.load("user-media");
    expect(JSON.stringify(persistedBeforeRetry ?? {})).not.toContain(secretAttachmentToken);

    // 服务恢复后手动调用 retryFailedMessage，验证仍携带原 clientMsgId 与 attachmentToken 并成功
    await engine.retryFailedMessage("s:user-media:peer-2", failedMsg.clientMsgId);

    const chatSendFrames = ws.sent
      .map(decodeClientFrame)
      .filter((f) => f.command === CommandType.CHAT_SEND);
    expect(chatSendFrames).toHaveLength(3);
    const retriedWire = chatSendFrames[2].chatMessage;
    expect(retriedWire?.clientMsgId).toBe(failedMsg.clientMsgId);
    expect(retriedWire?.attributes?.attachmentToken).toBe(secretAttachmentToken);
    expect(retriedWire?.attributes?.replyToMsgId).toBe("srv-reply-0");

    const updatedMsgs = engine.getMessages("s:user-media:peer-2");
    expect(updatedMsgs).toHaveLength(1);
    expect(updatedMsgs[0].deliveryState).toBe("broker_accepted");
    expect(updatedMsgs[0].attributes?.attachmentToken).toBeUndefined();

    // 发送成功后清理对应内存临时发送参数
    expect(
      (engine as unknown as { pendingRetrySendParams: Map<string, unknown> }).pendingRetrySendParams.has(
        failedMsg.clientMsgId,
      ),
    ).toBe(false);

    await engine.stop();
  });

  it("merges self CHAT_RECV echo into committed state and never regresses on late broker_accepted", () => {
    const initial = [
      {
        localId: "cli-commit-1",
        conversationId: "s:u1:u2",
        seq: 0,
        clientMsgId: "cli-commit-1",
        serverMsgId: "srv-commit-1",
        senderId: "u1",
        senderName: "u1",
        receiverId: "u2",
        groupId: "",
        contentType: 101,
        chatType: 1,
        text: "hello",
        sendTime: 1000,
        createTime: 1000,
        status: MessageStatus.ACCEPTED,
        deliveryState: "broker_accepted" as const,
        revoked: false,
      },
    ];

    const afterEcho = mergeConversationMessages(
      initial,
      [
        {
          ...initial[0],
          localId: "srv-commit-1",
          seq: 42,
          status: MessageStatus.DELIVERED,
          deliveryState: "committed" as const,
        },
      ],
      "u1",
      0,
      0,
    );
    expect(afterEcho).toHaveLength(1);
    expect(afterEcho[0].seq).toBe(42);
    expect(afterEcho[0].deliveryState).toBe("committed");

    // 迟到的 broker_accepted 不得把 committed 回退
    const afterLateAck = mergeConversationMessages(
      afterEcho,
      [{ ...initial[0], deliveryState: "broker_accepted" as const }],
      "u1",
      0,
      0,
    );
    expect(afterLateAck[0].deliveryState).toBe("committed");

    // 对端送达与已读水位继续推进状态
    const afterDelivered = mergeConversationMessages(afterLateAck, [], "u1", 42, 0);
    expect(afterDelivered[0].deliveryState).toBe("delivered");
    const afterRead = mergeConversationMessages(afterDelivered, [], "u1", 42, 42);
    expect(afterRead[0].deliveryState).toBe("read");
  });

  it("preserves messages from distinct senders that share the same clientMsgId", () => {
    const peerMsg = {
      localId: "srv-peer-1",
      conversationId: "g:group-1",
      seq: 10,
      clientMsgId: "shared-cid",
      serverMsgId: "srv-peer-1",
      senderId: "u2",
      senderName: "u2",
      receiverId: "",
      groupId: "group-1",
      contentType: 101,
      chatType: 2,
      text: "from peer",
      sendTime: 1000,
      createTime: 1000,
      status: MessageStatus.DELIVERED,
      deliveryState: "delivered" as const,
      revoked: false,
    };
    const selfOptimistic = {
      localId: "shared-cid",
      conversationId: "g:group-1",
      seq: 0,
      clientMsgId: "shared-cid",
      serverMsgId: "",
      senderId: "u1",
      senderName: "u1",
      receiverId: "",
      groupId: "group-1",
      contentType: 101,
      chatType: 2,
      text: "from self",
      sendTime: 1001,
      createTime: 1001,
      status: MessageStatus.CREATED,
      deliveryState: "sending" as const,
      revoked: false,
    };

    const merged = mergeConversationMessages([peerMsg], [selfOptimistic], "u1", 0, 0);
    expect(merged).toHaveLength(2);

    const selfEcho = {
      ...selfOptimistic,
      localId: "srv-self-1",
      seq: 11,
      serverMsgId: "srv-self-1",
      status: MessageStatus.DELIVERED,
      deliveryState: "committed" as const,
    };
    const finalList = mergeConversationMessages(merged, [selfEcho], "u1", 0, 0);
    expect(finalList).toHaveLength(2);
    expect(finalList[0].serverMsgId).toBe("srv-peer-1");
    expect(finalList[0].senderId).toBe("u2");
    expect(finalList[1].serverMsgId).toBe("srv-self-1");
    expect(finalList[1].senderId).toBe("u1");
    expect(finalList[1].deliveryState).toBe("committed");
  });

  it("discovers viewless super group from watermarks during bootstrapHttp and pulls its last message", async () => {
    let latestConvs: ConversationRecord[] = [];
    const engine = new CheeseSyncEngine(defaultEndpoints, {
      onConversationsChanged: (list) => {
        latestConvs = list;
      },
    });
    const fakeHttp = {
      syncConversationsIncremental: vi.fn().mockResolvedValue({
        versionId: "v1",
        version: 1,
        idHash: 0,
        full: true,
        insert: [],
        update: [],
        delete: [],
        readStateChangedConversationIds: [],
      }),
      getConversationReadSnapshots: vi.fn().mockResolvedValue([
        { conversationId: "g:mega-100k", readSeq: 0, maxSeq: 1, unreadCount: 1 },
      ]),
      getConversationMaxSeqs: vi.fn().mockResolvedValue([
        { conversationId: "g:mega-100k", maxSeq: 1 },
      ]),
      listFriends: vi.fn().mockResolvedValue([]),
      listIncomingFriendRequests: vi.fn().mockResolvedValue([]),
      listOutgoingFriendRequests: vi.fn().mockResolvedValue([]),
      listGroups: vi.fn().mockResolvedValue([
        { groupId: "mega-100k", groupName: "Mega Super Group", status: 1, memberCount: 100000 },
      ]),
      listBlacklist: vi.fn().mockResolvedValue([]),
      getUserSettings: vi.fn().mockResolvedValue({ receiveOpt: 0 }),
      getUserProfile: vi.fn().mockResolvedValue({ userId: "member-100000", nickname: "Tail" }),
      getUsersBatch: vi.fn().mockResolvedValue([]),
      pullMessages: vi.fn().mockResolvedValue([
        {
          conversationId: "g:mega-100k",
          endSeq: 1,
          completed: true,
          messages: [
            {
              localId: "srv-mega-1",
              conversationId: "g:mega-100k",
              seq: 1,
              clientMsgId: "c-mega-1",
              serverMsgId: "srv-mega-1",
              senderId: "member-1",
              senderName: "member-1",
              receiverId: "",
              groupId: "mega-100k",
              contentType: ContentType.TEXT,
              chatType: ChatType.GROUP,
              text: "only-last-message",
              sendTime: 1000,
              createTime: 1000,
              status: MessageStatus.DELIVERED,
              deliveryState: "delivered" as const,
              revoked: false,
            },
          ],
        },
      ]),
    };
    (engine as unknown as { http: unknown }).http = fakeHttp;
    (engine as unknown as { session: SessionState }).session = {
      userId: "member-100000",
      token: "tok-super",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "Tail",
      avatarUrl: "",
      loginMode: "token",
    };

    await engine.bootstrapHttp();

    const discovered = latestConvs.find((c) => c.conversationId === "g:mega-100k");
    expect(discovered).toBeDefined();
    expect(discovered?.maxSeq).toBe(1);
    expect(discovered?.unreadCount).toBe(1);
    expect(discovered?.title).toBe("Mega Super Group");

    const pulled = await engine.pullLatestMessages("g:mega-100k");
    expect(pulled).toHaveLength(1);
    expect(pulled[0].serverMsgId).toBe("srv-mega-1");
  });

  it("converges broker_accepted self message to FAILED on online ContentType=7004 without persisting frame or advancing maxSeq", () => {
    const convId = "g:group1";
    const sendDeliveryAck = vi.fn();
    let latestMsgs: MessageRecord[] = [];
    const rejectedEvents: MessageSendRejectedPayload[] = [];
    const incomingEvents: MessageRecord[] = [];

    const engine = new CheeseSyncEngine(defaultEndpoints, {
      onMessagesChanged: (cid, list) => {
        if (cid === convId) latestMsgs = list;
      },
      onMessageSendRejected: (payload) => {
        rejectedEvents.push(payload);
      },
      onIncomingMessage: (_cid, msg) => {
        incomingEvents.push(msg);
      },
    });
    (engine as unknown as { session: SessionState }).session = {
      userId: "u1",
      token: "tok-u1",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "Alice",
      loginMode: "token",
    };
    (engine as unknown as { ws: { sendDeliveryAck: typeof sendDeliveryAck } }).ws = {
      sendDeliveryAck,
    };

    const conv = makeConv(convId, 1000);
    conv.kind = "group";
    conv.conversationType = ChatType.GROUP;
    conv.maxSeq = 5;
    conv.unreadCount = 0;
    (engine as unknown as { conversations: Map<string, ConversationRecord> }).conversations.set(convId, conv);

    const peerMsg = makeMsg({
      localId: "srv-peer-5",
      conversationId: convId,
      seq: 5,
      clientMsgId: "cmsg_shared",
      serverMsgId: "srv-peer-5",
      senderId: "u2",
      groupId: "group1",
      chatType: ChatType.GROUP,
      text: "from peer",
      status: MessageStatus.DELIVERED,
      deliveryState: "delivered",
    });
    const selfAccepted = makeMsg({
      localId: "cmsg_shared",
      conversationId: convId,
      seq: 0,
      clientMsgId: "cmsg_shared",
      serverMsgId: "smsg_1",
      senderId: "u1",
      groupId: "group1",
      chatType: ChatType.GROUP,
      text: "from self",
      status: MessageStatus.ACCEPTED,
      deliveryState: "broker_accepted",
    });
    (engine as unknown as { messagesByConv: Map<string, MessageRecord[]> }).messagesByConv.set(convId, [
      peerMsg,
      selfAccepted,
    ]);

    const payloadJson = JSON.stringify({
      conversationId: convId,
      serverMsgId: "smsg_1",
      clientMsgId: "cmsg_shared",
      senderId: "u1",
      code: 1103,
      permission: "NOT_MEMBER",
      reason: "not in group",
      rejectedAt: 1735368000000,
    });
    engine.handleIncomingWsMessage({
      seq: 99,
      serverMsgId: "ctrl-7004",
      senderId: "system",
      chatType: ChatType.NOTIFICATION,
      contentType: ContentType.MESSAGE_SEND_REJECTED,
      content: encodeUtf8(payloadJson),
      sendTime: 1735368000000,
    });

    expect(latestMsgs).toHaveLength(2);
    expect(latestMsgs.some((m) => m.contentType === ContentType.MESSAGE_SEND_REJECTED)).toBe(false);
    const updatedPeer = latestMsgs.find((m) => m.senderId === "u2");
    const updatedSelf = latestMsgs.find((m) => m.senderId === "u1");
    expect(updatedPeer?.deliveryState).toBe("delivered");
    expect(updatedPeer?.status).toBe(MessageStatus.DELIVERED);
    expect(updatedSelf?.status).toBe(MessageStatus.FAILED);
    expect(updatedSelf?.deliveryState).toBe("failed");
    expect(updatedSelf?.errorCode).toBe(1103);
    expect(updatedSelf?.errorReason).toBe("not in group");

    expect(conv.maxSeq).toBe(5);
    expect(conv.unreadCount).toBe(0);
    expect(sendDeliveryAck).not.toHaveBeenCalled();
    expect(incomingEvents).toHaveLength(0);
    expect(rejectedEvents).toHaveLength(1);
    expect(rejectedEvents[0].code).toBe(1103);

    // 另一发送方的拒收事件绝不得影响当前用户的消息
    engine.handleMessageSendRejected({
      conversationId: convId,
      serverMsgId: "",
      clientMsgId: "cmsg_shared",
      senderId: "u2",
      code: 1103,
      reason: "other sender",
      rejectedAt: 1735368000001,
    });
    expect(rejectedEvents).toHaveLength(1);
  });

  it("never downgrades an already committed/delivered/read message on stale rejection", () => {
    const convId = "g:group1";
    const engine = new CheeseSyncEngine(defaultEndpoints, {});
    (engine as unknown as { session: SessionState }).session = {
      userId: "u1",
      token: "tok-u1",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "Alice",
      loginMode: "token",
    };
    (engine as unknown as { messagesByConv: Map<string, MessageRecord[]> }).messagesByConv.set(convId, [
      makeMsg({
        localId: "smsg_committed",
        conversationId: convId,
        seq: 42,
        clientMsgId: "cmsg_committed",
        serverMsgId: "smsg_committed",
        senderId: "u1",
        groupId: "group1",
        chatType: ChatType.GROUP,
        status: MessageStatus.DELIVERED,
        deliveryState: "committed",
      }),
    ]);

    engine.handleIncomingWsMessage({
      contentType: ContentType.MESSAGE_SEND_REJECTED,
      content: encodeUtf8(
        JSON.stringify({
          conversationId: convId,
          serverMsgId: "smsg_committed",
          clientMsgId: "cmsg_committed",
          senderId: "u1",
          code: 1103,
          permission: "NOT_MEMBER",
          reason: "stale online",
          rejectedAt: 1735368000000,
        }),
      ),
    });

    const msgs = engine.getMessages(convId);
    expect(msgs).toHaveLength(1);
    expect(msgs[0].seq).toBe(42);
    expect(msgs[0].status).toBe(MessageStatus.DELIVERED);
    expect(msgs[0].deliveryState).toBe("committed");
  });

  it("parses peerDeliveredSeq from /read-snapshots and /read-snapshots/page defaulting omitted values to 0", async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes("/api/im/conversations/read-snapshots/page")) {
        return new Response(
          JSON.stringify({
            items: [
              {
                conversationId: "s:u1:u2",
                readSeq: 5,
                maxSeq: 8,
                unreadCount: 0,
                peerDeliveredSeq: 7,
              },
              {
                conversationId: "g:grp-1",
                readSeq: 3,
                maxSeq: 4,
                unreadCount: 1,
              },
            ],
            nextCursor: "8|s:u1:u2",
            hasMore: true,
          }),
          { status: 200 },
        );
      }
      if (url.includes("/api/im/conversations/read-snapshots")) {
        return new Response(
          JSON.stringify([
            {
              conversationId: "s:u1:u2",
              readSeq: 5,
              maxSeq: 8,
              unreadCount: 0,
              peerDeliveredSeq: 8,
            },
            {
              conversationId: "g:grp-1",
              readSeq: 3,
              maxSeq: 4,
              unreadCount: 1,
            },
          ]),
          { status: 200 },
        );
      }
      return new Response("not found", { status: 404 });
    });

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local" },
      {},
      { fetch: fetchMock as unknown as typeof fetch },
    );
    const list = await engine.http.getConversationReadSnapshots("tok-1");
    expect(list).toEqual([
      { conversationId: "s:u1:u2", readSeq: 5, maxSeq: 8, unreadCount: 0, peerDeliveredSeq: 8, peerReadSeq: 0 },
      { conversationId: "g:grp-1", readSeq: 3, maxSeq: 4, unreadCount: 1, peerDeliveredSeq: 0, peerReadSeq: 0 },
    ]);

    const page = await engine.http.getConversationReadSnapshotsPage("tok-1", {
      cursor: "0|",
      limit: 2,
    });
    expect(page).toEqual({
      items: [
        { conversationId: "s:u1:u2", readSeq: 5, maxSeq: 8, unreadCount: 0, peerDeliveredSeq: 7, peerReadSeq: 0 },
        { conversationId: "g:grp-1", readSeq: 3, maxSeq: 4, unreadCount: 1, peerDeliveredSeq: 0, peerReadSeq: 0 },
      ],
      nextCursor: "8|s:u1:u2",
      hasMore: true,
    });
  });

  it("recovers peerDeliveredSeq and advances committed/sent outgoing messages to delivered on reconnect solely via readSnapshots", async () => {
    const convId = "s:u1:u2";
    let snapshotPeerDeliveredSeq = 12;
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes("/api/im/conversations/sync/incremental")) {
        return new Response(
          JSON.stringify({
            versionId: "v1",
            version: 1,
            idHash: 1,
            full: false,
            insert: [],
            update: [
              {
                conversationId: convId,
                conversationType: ChatType.PRIVATE,
                targetId: "u2",
                title: "u2",
                unreadCount: 0,
              },
            ],
            delete: [],
          }),
          { status: 200 },
        );
      }
      if (url.includes("/api/im/conversations/read-snapshots")) {
        return new Response(
          JSON.stringify([
            {
              conversationId: convId,
              readSeq: 13,
              maxSeq: 13,
              unreadCount: 0,
              peerDeliveredSeq: snapshotPeerDeliveredSeq,
            },
          ]),
          { status: 200 },
        );
      }
      if (url.includes("/api/im/conversations/max-seqs")) {
        return new Response(
          JSON.stringify([{ conversationId: convId, maxSeq: 13 }]),
          { status: 200 },
        );
      }
      if (url.includes("/api/im/user/settings")) {
        return new Response(JSON.stringify({ receiveOpt: 0 }), { status: 200 });
      }
      if (url.includes("/api/im/user/profile")) {
        return new Response(JSON.stringify({ userId: "u1", nickname: "u1", avatarUrl: "" }), {
          status: 200,
        });
      }
      return new Response(JSON.stringify([]), { status: 200 });
    });

    const changedPayloads: MessageRecord[][] = [];
    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local" },
      {
        onMessagesChanged: (cid, list) => {
          if (cid === convId) {
            changedPayloads.push(list);
          }
        },
      },
      { fetch: fetchMock as unknown as typeof fetch },
    );
    (engine as unknown as { session: SessionState }).session = makeSession("u1", "tok-u1");

    const conv = makeConv(convId, 1000);
    (engine as unknown as { conversations: Map<string, ConversationRecord> }).conversations.set(
      convId,
      conv,
    );
    (engine as unknown as { messagesByConv: Map<string, MessageRecord[]> }).messagesByConv.set(
      convId,
      [
        makeMsg({
          localId: "srv-11",
          conversationId: convId,
          seq: 11,
          clientMsgId: "c-11",
          serverMsgId: "srv-11",
          senderId: "u1",
          deliveryState: "sent",
        }),
        makeMsg({
          localId: "srv-12",
          conversationId: convId,
          seq: 12,
          clientMsgId: "c-12",
          serverMsgId: "srv-12",
          senderId: "u1",
          deliveryState: "committed",
        }),
        makeMsg({
          localId: "srv-13",
          conversationId: convId,
          seq: 13,
          clientMsgId: "c-13",
          serverMsgId: "srv-13",
          senderId: "u1",
          deliveryState: "committed",
        }),
      ],
    );

    // 断线重连后仅靠 bootstrapHttp (readSnapshots 返回 peerDeliveredSeq=12，无在线 CHAT_DELIVERY、无 controlEvents)
    await engine.bootstrapHttp();

    const updatedConv = engine.getConversations().find((c) => c.conversationId === convId);
    expect(updatedConv?.peerDeliveredSeq).toBe(12);
    const msgs = engine.getMessages(convId);
    expect(msgs.map((m) => [m.seq, m.deliveryState])).toEqual([
      [11, "delivered"],
      [12, "delivered"],
      [13, "committed"],
    ]);
    expect(changedPayloads.length).toBeGreaterThan(0);

    // 单调性保护：若后续快照返回更低的 peerDeliveredSeq，不得回退水位与消息状态
    snapshotPeerDeliveredSeq = 5;
    await engine.bootstrapHttp();
    expect(engine.getConversations().find((c) => c.conversationId === convId)?.peerDeliveredSeq).toBe(
      12,
    );
    expect(engine.getMessages(convId).map((m) => m.deliveryState)).toEqual([
      "delivered",
      "delivered",
      "committed",
    ]);
  });

  it("ensures authoritative server history (seq > 0) always overwrites optimistic local payload across clientMsgId and serverMsgId", () => {
    // 场景 1：本地残留伪造/复用 clientMsgId 的乐观消息（seq === 0），服务端拉回权威历史（seq > 0）
    const tamperedOptimistic = makeMsg({
      localId: "c-reuse-1",
      clientMsgId: "c-reuse-1",
      serverMsgId: "",
      seq: 0,
      contentType: ContentType.IMAGE,
      text: '{"attachmentId":"fake-local"}',
      sendTime: 9999,
      createTime: 9999,
      deliveryState: "sending",
    });
    const authoritativeByClientMsgId = makeMsg({
      localId: "srv-auth-1",
      clientMsgId: "c-reuse-1",
      serverMsgId: "srv-auth-1",
      seq: 21,
      contentType: ContentType.TEXT,
      text: "authoritative server text",
      sendTime: 5000,
      createTime: 5001,
      status: MessageStatus.DELIVERED,
      deliveryState: "committed",
    });

    const merged1 = mergeConversationMessages(
      [tamperedOptimistic],
      [authoritativeByClientMsgId],
      "u1",
      0,
      0,
    );
    expect(merged1).toHaveLength(1);
    expect(merged1[0].seq).toBe(21);
    expect(merged1[0].serverMsgId).toBe("srv-auth-1");
    expect(merged1[0].contentType).toBe(ContentType.TEXT);
    expect(merged1[0].text).toBe("authoritative server text");
    expect(merged1[0].sendTime).toBe(5000);
    expect(merged1[0].createTime).toBe(5001);

    // 场景 2：权威历史已在本地（seq > 0），迟到的乐观/未定序回执（seq === 0，同 serverMsgId 或 clientMsgId）不得反向污染权威内容
    const lateTamperedUnsequenced = makeMsg({
      localId: "c-reuse-1",
      clientMsgId: "c-reuse-1",
      serverMsgId: "srv-auth-1",
      seq: 0,
      contentType: ContentType.CUSTOM,
      text: "forged late local text",
      sendTime: 88888,
      createTime: 88889,
      deliveryState: "broker_accepted",
    });
    const merged2 = mergeConversationMessages(
      merged1,
      [lateTamperedUnsequenced],
      "u1",
      21,
      0,
    );
    expect(merged2).toHaveLength(1);
    expect(merged2[0].seq).toBe(21);
    expect(merged2[0].serverMsgId).toBe("srv-auth-1");
    expect(merged2[0].contentType).toBe(ContentType.TEXT);
    expect(merged2[0].text).toBe("authoritative server text");
    expect(merged2[0].sendTime).toBe(5000);
    expect(merged2[0].deliveryState).toBe("delivered");

    // 场景 3：权威历史的空正文（msg.text === ""）同样必须覆盖本地乐观非空伪正文
    const optimisticNonEmpty = makeMsg({
      localId: "c-empty-auth",
      clientMsgId: "c-empty-auth",
      serverMsgId: "srv-empty-auth",
      seq: 0,
      text: "stale optimistic text",
      sendTime: 7000,
      deliveryState: "broker_accepted",
    });
    const authoritativeEmpty = makeMsg({
      localId: "srv-empty-auth",
      clientMsgId: "c-empty-auth",
      serverMsgId: "srv-empty-auth",
      seq: 22,
      text: "",
      contentType: ContentType.CUSTOM,
      sendTime: 6500,
      status: MessageStatus.DELIVERED,
      deliveryState: "committed",
    });
    const merged3 = mergeConversationMessages(
      [optimisticNonEmpty],
      [authoritativeEmpty],
      "u1",
      0,
      0,
    );
    expect(merged3).toHaveLength(1);
    expect(merged3[0].seq).toBe(22);
    expect(merged3[0].text).toBe("");
    expect(merged3[0].contentType).toBe(ContentType.CUSTOM);
    expect(merged3[0].sendTime).toBe(6500);
  });
});

describe("syncEngine CHAT_DELIVERY policy and read/unread semantics", () => {
  it.each([null, "u1", "u2", "u3"])("discards a late history response after logout or login as %s", async (next) => {
    const onMessagesChanged = vi.fn();
    const sendDeliveryAck = vi.fn();
    const engine = new CheeseSyncEngine(defaultEndpoints, { onMessagesChanged });
    const state = engine as unknown as {
      session: SessionState | null;
      http: { pullMessages: () => Promise<unknown> };
      ws: { sendDeliveryAck: typeof sendDeliveryAck };
      messagesByConv: Map<string, MessageRecord[]>;
      userNicknames: Map<string, string>;
    };
    let resolvePull!: (items: unknown[]) => void;
    const response = new Promise<unknown[]>((resolve) => { resolvePull = resolve; });
    state.session = makeSession("u1", "old");
    state.http.pullMessages = () => response;
    state.ws.sendDeliveryAck = sendDeliveryAck;
    const pending = engine.pullLatestMessages("s:u1:u2");
    await engine.stop();
    if (next) state.session = makeSession(next, "new");
    resolvePull([{
      conversationId: "s:u1:u2",
      messages: [makeMsg({ seq: 1, senderId: "u1", senderName: "Alice" }),
                 makeMsg({ seq: 2, senderId: "u2", senderName: "Bob", serverMsgId: "second" })],
    }]);
    expect(await pending).toEqual([]);
    expect(state.messagesByConv.size).toBe(0);
    expect(state.userNicknames.size).toBe(0);
    expect(onMessagesChanged).not.toHaveBeenCalled();
    expect(sendDeliveryAck).not.toHaveBeenCalled();
  });

  it("sends CHAT_DELIVERY only for canonical s: peer messages on live receive and pull, never for self-echo or invalid s:", async () => {
    const sendDeliveryAck = vi.fn();
    const sendReadWatermark = vi.fn();
    const ackReadSeq = vi.fn().mockResolvedValue(undefined);
    const engine = new CheeseSyncEngine(defaultEndpoints);

    (engine as unknown as {
      session: SessionState;
      ws: {
        sendDeliveryAck: typeof sendDeliveryAck;
        sendReadWatermark: typeof sendReadWatermark;
        sendChatMessage: () => Promise<never>;
      };
      http: {
        pullMessages: ReturnType<typeof vi.fn>;
        ackReadSeq: typeof ackReadSeq;
        getUserProfiles: ReturnType<typeof vi.fn>;
      };
    }).ws = {
      sendDeliveryAck,
      sendReadWatermark,
      sendChatMessage: vi.fn(),
    };
    const fakeHttp = {
      pullMessages: vi.fn().mockImplementation(async (_token: string, ranges: Array<{ conversationId: string }>) => {
        const convId = ranges[0]?.conversationId;
        if (convId === "s:u1:u2") {
          return [
            {
              conversationId: "s:u1:u2",
              endSeq: 4,
              completed: true,
              messages: [
                makeMsg({
                  localId: "srv-s-3",
                  conversationId: "s:u1:u2",
                  seq: 3,
                  serverMsgId: "srv-s-3",
                  senderId: "u2",
                  receiverId: "u1",
                  text: "peer-pull",
                }),
                makeMsg({
                  localId: "srv-s-4",
                  conversationId: "s:u1:u2",
                  seq: 4,
                  serverMsgId: "srv-s-4",
                  senderId: "u1",
                  receiverId: "u2",
                  text: "self-pull",
                }),
              ],
            },
          ];
        }
        return [
          {
            conversationId: convId,
            endSeq: 2,
            completed: true,
            messages: [
              makeMsg({
                localId: `srv-${convId}-1`,
                conversationId: convId,
                seq: 1,
                serverMsgId: `srv-${convId}-1`,
                senderId: convId === "s:u2:u1" ? "u2" : "u3",
                receiverId: convId === "s:u2:u1" ? "u1" : "u2",
                text: "invalid-direct",
              }),
            ],
          },
        ];
      }),
      ackReadSeq,
      getUserProfiles: vi.fn().mockResolvedValue([]),
    };
    (engine as unknown as { http: typeof fakeHttp }).http = fakeHttp;
    (engine as unknown as { session: SessionState }).session = {
      userId: "u1",
      token: "tok",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "u1",
      avatarUrl: "",
      loginMode: "token",
    };

    // 1. 实时收到规范单聊对端消息 -> 发送 CHAT_DELIVERY
    engine.handleIncomingWsMessage({
      clientMsgId: "c-peer-1",
      serverMsgId: "srv-peer-1",
      senderId: "u2",
      receiverId: "u1",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.TEXT,
      content: encodeUtf8("hi from u2"),
      sendTime: 1000,
      seq: 1,
    });
    expect(sendDeliveryAck).toHaveBeenCalledTimes(1);
    expect(sendDeliveryAck).toHaveBeenLastCalledWith("s:u1:u2", 1);

    // 2. 实时收到规范单聊本人回显 -> 不发 CHAT_DELIVERY，仍落盘且不增未读
    engine.handleIncomingWsMessage({
      clientMsgId: "c-self-2",
      serverMsgId: "srv-self-2",
      senderId: "u1",
      receiverId: "u2",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.TEXT,
      content: encodeUtf8("my echo"),
      sendTime: 1100,
      seq: 2,
    });
    expect(sendDeliveryAck).toHaveBeenCalledTimes(1);
    expect(engine.getMessages("s:u1:u2")).toHaveLength(2);
    expect(engine.getConversations().find((c) => c.conversationId === "s:u1:u2")?.unreadCount).toBe(1);

    // 3. 实时收到缺少对端 ID 的异常单聊帧（派生为 s::u1）-> 不发 CHAT_DELIVERY
    engine.handleIncomingWsMessage({
      clientMsgId: "c-bad-1",
      serverMsgId: "srv-bad-1",
      senderId: "",
      receiverId: "",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.TEXT,
      content: encodeUtf8("malformed"),
      sendTime: 1200,
      seq: 1,
    });
    expect(sendDeliveryAck).toHaveBeenCalledTimes(1);

    // 4. 历史补拉：规范 s: 仅按对端消息 max seq（seq=3）发 ACK；非规范 s: 不发 ACK
    const directConv = engine.ensureConversationRecord("s:u1:u2");
    directConv.maxSeq = 4;
    await engine.pullLatestMessages("s:u1:u2");
    expect(sendDeliveryAck).toHaveBeenCalledTimes(2);
    expect(sendDeliveryAck).toHaveBeenLastCalledWith("s:u1:u2", 3);

    for (const badDirect of ["s:u2:u1", "s:u2:u3", "s:u1:"]) {
      await engine.pullLatestMessages(badDirect);
      expect(engine.getMessages(badDirect)).toHaveLength(1);
    }
    expect(sendDeliveryAck).toHaveBeenCalledTimes(2);
  });

  it("never sends CHAT_DELIVERY for normal group, super group, or notifications while preserving persistence, preview, and unread", async () => {
    const sendDeliveryAck = vi.fn();
    const sendReadWatermark = vi.fn();
    const incomingEvents: MessageRecord[] = [];
    const engine = new CheeseSyncEngine(defaultEndpoints, {
      onIncomingMessage: (_convId, msg) => incomingEvents.push(msg),
    });

    (engine as unknown as {
      ws: {
        sendDeliveryAck: typeof sendDeliveryAck;
        sendReadWatermark: typeof sendReadWatermark;
      };
    }).ws = {
      sendDeliveryAck,
      sendReadWatermark,
    };
    const fakeHttp = {
      pullMessages: vi.fn().mockImplementation(async (_token: string, ranges: Array<{ conversationId: string }>) => {
        const convId = ranges[0]?.conversationId;
        if (convId === "g:crew") {
          return [
            {
              conversationId: "g:crew",
              endSeq: 1,
              completed: true,
              messages: [
                makeMsg({
                  localId: "g-hist-1",
                  conversationId: "g:crew",
                  seq: 1,
                  serverMsgId: "g-hist-1",
                  senderId: "u2",
                  groupId: "crew",
                  chatType: ChatType.GROUP,
                  text: "group-hist-1",
                }),
              ],
            },
          ];
        }
        if (convId === "g:mega-100k") {
          return [
            {
              conversationId: "g:mega-100k",
              endSeq: 12,
              completed: true,
              messages: [
                makeMsg({
                  localId: "mg-hist-12",
                  conversationId: "g:mega-100k",
                  seq: 12,
                  serverMsgId: "mg-hist-12",
                  senderId: "u3",
                  groupId: "mega-100k",
                  chatType: ChatType.GROUP,
                  text: "super-hist-12",
                }),
              ],
            },
          ];
        }
        return [
          {
            conversationId: convId,
            endSeq: 1,
            completed: true,
            messages: [
              makeMsg({
                localId: `n-${convId}`,
                conversationId: convId,
                seq: 1,
                serverMsgId: `n-${convId}`,
                senderId: "sys",
                chatType: ChatType.NOTIFICATION,
                text: "notif",
              }),
            ],
          },
        ];
      }),
      ackReadSeq: vi.fn().mockResolvedValue(undefined),
      getUserProfiles: vi.fn().mockResolvedValue([]),
      listFriends: vi.fn().mockResolvedValue([]),
      listIncomingFriendRequests: vi.fn().mockResolvedValue([]),
      listOutgoingFriendRequests: vi.fn().mockResolvedValue([]),
      listGroups: vi.fn().mockResolvedValue([]),
    };
    (engine as unknown as { http: typeof fakeHttp }).http = fakeHttp;
    (engine as unknown as { session: SessionState }).session = {
      userId: "u1",
      token: "tok",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "u1",
      avatarUrl: "",
      loginMode: "token",
    };

    // 实时收到普通群、超级群、个人通知 n:、群通知 ng:
    engine.handleIncomingWsMessage({
      clientMsgId: "cg-2",
      serverMsgId: "sg-2",
      senderId: "u2",
      groupId: "crew",
      chatType: ChatType.GROUP,
      contentType: ContentType.TEXT,
      content: encodeUtf8("group live msg"),
      sendTime: 2000,
      seq: 2,
    });
    engine.handleIncomingWsMessage({
      clientMsgId: "cmg-11",
      serverMsgId: "smg-11",
      senderId: "u3",
      groupId: "mega-100k",
      chatType: ChatType.GROUP,
      contentType: ContentType.TEXT,
      content: encodeUtf8("super live msg"),
      sendTime: 2100,
      seq: 11,
    });
    engine.handleIncomingWsMessage({
      clientMsgId: "cn-1",
      serverMsgId: "sn-1",
      senderId: "sys",
      receiverId: "u1",
      chatType: ChatType.NOTIFICATION,
      contentType: ContentType.TEXT,
      content: encodeUtf8("personal notice"),
      sendTime: 2200,
      seq: 1,
    });
    engine.handleIncomingWsMessage({
      clientMsgId: "cng-1",
      serverMsgId: "sng-1",
      senderId: "sys",
      groupId: "crew",
      chatType: ChatType.NOTIFICATION,
      contentType: ContentType.TEXT,
      content: encodeUtf8("group notice"),
      sendTime: 2300,
      seq: 1,
    });

    // 历史补拉普通群（含 loadOlderMessages 补拉）、超级群（含 maxSeq 领先补拉）、通知
    await engine.loadOlderMessages("g:crew");
    const megaConvBeforePull = engine.ensureConversationRecord("g:mega-100k");
    megaConvBeforePull.maxSeq = 12;
    await engine.pullLatestMessages("g:mega-100k");
    await engine.pullLatestMessages("n:u1");
    await engine.pullLatestMessages("ng:crew");

    expect(fakeHttp.pullMessages).toHaveBeenCalledWith("tok", [{ conversationId: "g:crew", beginSeq: 1, endSeq: 1 }], 40);
    expect(fakeHttp.pullMessages).toHaveBeenCalledWith("tok", [{ conversationId: "g:mega-100k", beginSeq: 12, endSeq: 12 }], 40);
    expect(sendDeliveryAck).not.toHaveBeenCalled();

    // 普通群与超级群必须完整保留消息、预览、maxSeq、未读数和回调
    const crewConv = engine.getConversations().find((c) => c.conversationId === "g:crew");
    const megaConv = engine.getConversations().find((c) => c.conversationId === "g:mega-100k");
    expect(crewConv?.lastMessagePreview).toBe("group live msg");
    expect(crewConv?.maxSeq).toBe(2);
    expect(crewConv?.unreadCount).toBe(1);
    expect(megaConv?.lastMessagePreview).toBe("super live msg");
    expect(megaConv?.maxSeq).toBe(12);
    expect(megaConv?.unreadCount).toBe(1);
    expect(engine.getMessages("g:crew")).toHaveLength(2);
    expect(engine.getMessages("g:mega-100k")).toHaveLength(2);
    expect(incomingEvents.map((m) => m.conversationId)).toEqual(["g:crew", "g:mega-100k"]);
  });

  it("preserves foreground, background/window-hidden, and conversation-switch unread & read watermark behavior without sending group CHAT_DELIVERY", async () => {
    let windowVisible = true;
    const sendDeliveryAck = vi.fn();
    const sendReadWatermark = vi.fn();
    const ackReadSeq = vi.fn().mockResolvedValue(undefined);

    const engine = new CheeseSyncEngine(defaultEndpoints, {
      isConversationActivelyViewed: (convId) => windowVisible && convId !== "",
    });
    (engine as unknown as {
      ws: {
        sendDeliveryAck: typeof sendDeliveryAck;
        sendReadWatermark: typeof sendReadWatermark;
      };
    }).ws = {
      sendDeliveryAck,
      sendReadWatermark,
    };
    (engine as unknown as {
      http: {
        ackReadSeq: typeof ackReadSeq;
        getUserProfiles: ReturnType<typeof vi.fn>;
      };
    }).http = {
      ackReadSeq,
      getUserProfiles: vi.fn().mockResolvedValue([]),
    };
    (engine as unknown as { session: SessionState }).session = {
      userId: "u1",
      token: "tok",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "u1",
      avatarUrl: "",
      loginMode: "token",
    };

    engine.ensureConversationRecord("g:crew", "Crew");
    engine.ensureConversationRecord("s:u1:u2", "u2");

    // 1. 前台激活 g:crew 且窗口可见 -> 不发 CHAT_DELIVERY，但必须自动推进已读水位
    engine.setActiveConversation("g:crew");
    engine.handleIncomingWsMessage({
      clientMsgId: "fg-1",
      serverMsgId: "sfg-1",
      senderId: "u2",
      groupId: "crew",
      chatType: ChatType.GROUP,
      contentType: ContentType.TEXT,
      content: encodeUtf8("foreground group"),
      sendTime: 3000,
      seq: 5,
    });
    await Promise.resolve();
    let crewConv = engine.getConversations().find((c) => c.conversationId === "g:crew");
    expect(crewConv?.readSeq).toBe(5);
    expect(crewConv?.unreadCount).toBe(0);
    expect(sendReadWatermark).toHaveBeenCalledWith("g:crew", 5);
    expect(ackReadSeq).toHaveBeenCalledWith("tok", "g:crew", 5);
    expect(sendDeliveryAck).not.toHaveBeenCalled();

    // 2. 窗口隐藏（后台）时收到群消息 -> 累加未读，不推进已读水位，不发 CHAT_DELIVERY
    windowVisible = false;
    engine.handleIncomingWsMessage({
      clientMsgId: "bg-2",
      serverMsgId: "sbg-2",
      senderId: "u3",
      groupId: "crew",
      chatType: ChatType.GROUP,
      contentType: ContentType.TEXT,
      content: encodeUtf8("hidden window group"),
      sendTime: 3100,
      seq: 6,
    });
    crewConv = engine.getConversations().find((c) => c.conversationId === "g:crew");
    expect(crewConv?.readSeq).toBe(5);
    expect(crewConv?.unreadCount).toBe(1);
    expect(sendReadWatermark).toHaveBeenCalledTimes(1);
    expect(sendDeliveryAck).not.toHaveBeenCalled();

    // 3. 恢复前台并切换会话到 s:u1:u2 时收到 g:crew 新消息 -> g:crew 累加未读；
    //    在 s:u1:u2 收到对端消息 -> s:u1:u2 发 CHAT_DELIVERY 且推进 s:u1:u2 已读水位
    windowVisible = true;
    engine.setActiveConversation("s:u1:u2");
    engine.handleIncomingWsMessage({
      clientMsgId: "sw-3",
      serverMsgId: "ssw-3",
      senderId: "u2",
      groupId: "crew",
      chatType: ChatType.GROUP,
      contentType: ContentType.TEXT,
      content: encodeUtf8("other conv msg"),
      sendTime: 3200,
      seq: 7,
    });
    crewConv = engine.getConversations().find((c) => c.conversationId === "g:crew");
    expect(crewConv?.unreadCount).toBe(2);
    expect(crewConv?.readSeq).toBe(5);

    engine.handleIncomingWsMessage({
      clientMsgId: "sd-1",
      serverMsgId: "ssd-1",
      senderId: "u2",
      receiverId: "u1",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.TEXT,
      content: encodeUtf8("direct fg msg"),
      sendTime: 3300,
      seq: 1,
    });
    await Promise.resolve();
    const directConv = engine.getConversations().find((c) => c.conversationId === "s:u1:u2");
    expect(directConv?.readSeq).toBe(1);
    expect(directConv?.unreadCount).toBe(0);
    expect(sendDeliveryAck).toHaveBeenCalledTimes(1);
    expect(sendDeliveryAck).toHaveBeenCalledWith("s:u1:u2", 1);

    // 4. 用户切回 g:crew 并标记已读 -> g:crew 未读清零、已读水位推进到 7，依然零 CHAT_DELIVERY
    engine.setActiveConversation("g:crew");
    await engine.markConversationRead("g:crew");
    crewConv = engine.getConversations().find((c) => c.conversationId === "g:crew");
    expect(crewConv?.unreadCount).toBe(0);
    expect(crewConv?.readSeq).toBe(7);
    expect(sendReadWatermark).toHaveBeenLastCalledWith("g:crew", 7);
    expect(sendDeliveryAck).toHaveBeenCalledTimes(1);
  });

  it("suppresses CHAT_DELIVERY on live direct push, history pull, and loadOlderMessages when autoDeliveryAck is false while keeping CHAT_READ intact", async () => {
    const sendDeliveryAck = vi.fn();
    const sendReadWatermark = vi.fn();
    const ackReadSeq = vi.fn().mockResolvedValue(undefined);
    const pullMessages = vi.fn().mockImplementation(async (_token: string, ranges: Array<{ conversationId: string; beginSeq: number; endSeq: number }>) => {
      const range = ranges[0];
      if (!range) return [];
      const convId = range.conversationId;
      if (convId === "s:u1:u2") {
        if (range.beginSeq === 1 && range.endSeq === 10) {
          return [
            {
              conversationId: convId,
              endSeq: 10,
              completed: true,
              messages: [
                makeMsg({
                  localId: "srv-old-1",
                  conversationId: convId,
                  seq: 5,
                  serverMsgId: "srv-old-1",
                  senderId: "u2",
                  receiverId: "u1",
                  text: "older-direct",
                }),
              ],
            },
          ];
        }
        return [
          {
            conversationId: convId,
            endSeq: range.endSeq,
            completed: true,
            messages: [
              makeMsg({
                localId: `srv-pull-${range.beginSeq}`,
                conversationId: convId,
                seq: range.endSeq,
                serverMsgId: `srv-pull-${range.beginSeq}`,
                senderId: "u2",
                receiverId: "u1",
                text: "pulled-direct",
              }),
            ],
          },
        ];
      }
      return [
        {
          conversationId: convId,
          endSeq: range.endSeq,
          completed: true,
          messages: [
            makeMsg({
              localId: `srv-${convId}-1`,
              conversationId: convId,
              seq: 1,
              serverMsgId: `srv-${convId}-1`,
              senderId: "u2",
              receiverId: "",
              groupId: convId.startsWith("g:") ? convId.slice(2) : "",
              chatType: convId.startsWith("g:") ? ChatType.GROUP : ChatType.PRIVATE,
              text: "group-or-notif",
            }),
          ],
        },
      ];
    });

    const engine = new CheeseSyncEngine(
      defaultEndpoints,
      { isConversationActivelyViewed: () => false },
      {
        cacheStore: new MemoryUserCacheStore(),
        autoDeliveryAck: false,
      },
    );
    (engine as unknown as {
      session: SessionState;
      ws: {
        sendDeliveryAck: typeof sendDeliveryAck;
        sendReadWatermark: typeof sendReadWatermark;
      };
      http: {
        pullMessages: typeof pullMessages;
        ackReadSeq: typeof ackReadSeq;
        getUserProfiles: ReturnType<typeof vi.fn>;
      };
    }).ws = {
      sendDeliveryAck,
      sendReadWatermark,
    };
    (engine as unknown as {
      http: {
        pullMessages: typeof pullMessages;
        ackReadSeq: typeof ackReadSeq;
        getUserProfiles: ReturnType<typeof vi.fn>;
        listFriends: ReturnType<typeof vi.fn>;
        listIncomingFriendRequests: ReturnType<typeof vi.fn>;
        listOutgoingFriendRequests: ReturnType<typeof vi.fn>;
        listGroups: ReturnType<typeof vi.fn>;
      };
    }).http = {
      pullMessages,
      ackReadSeq,
      getUserProfiles: vi.fn().mockResolvedValue([]),
      listFriends: vi.fn().mockResolvedValue([]),
      listIncomingFriendRequests: vi.fn().mockResolvedValue([]),
      listOutgoingFriendRequests: vi.fn().mockResolvedValue([]),
      listGroups: vi.fn().mockResolvedValue([]),
    };
    (engine as unknown as { session: SessionState }).session = {
      userId: "u1",
      token: "tok",
      deviceId: "vscode-1",
      platformId: PlatformType.CLI,
      nickname: "u1",
      avatarUrl: "",
      loginMode: "token",
    };

    // 1. 实时单聊推送 -> 0 次 sendDeliveryAck
    engine.handleIncomingWsMessage({
      clientMsgId: "vsc-live-1",
      serverMsgId: "srv-vsc-live-1",
      senderId: "u2",
      receiverId: "u1",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.TEXT,
      content: encodeUtf8("live direct"),
      sendTime: 4000,
      seq: 50,
    });
    expect(engine.getMessages("s:u1:u2")).toHaveLength(1);
    expect(sendDeliveryAck).not.toHaveBeenCalled();

    // 2. pullSeqRange / pullLatestMessages / loadOlderMessages 拉取单聊历史 -> 0 次 sendDeliveryAck
    const pullSeqRange = (engine as unknown as {
      pullSeqRange: (conversationId: string, beginSeq: number, endSeq: number) => Promise<MessageRecord[]>;
    }).pullSeqRange.bind(engine);
    await pullSeqRange("s:u1:u2", 51, 52);
    const directConv = engine.ensureConversationRecord("s:u1:u2");
    directConv.maxSeq = 55;
    await engine.pullLatestMessages("s:u1:u2");
    await engine.loadOlderMessages("s:u1:u2");
    expect(sendDeliveryAck).not.toHaveBeenCalled();

    // 3. 群聊与通知消息 -> 依然 0 次 sendDeliveryAck
    engine.handleIncomingWsMessage({
      clientMsgId: "vsc-grp-1",
      serverMsgId: "srv-vsc-grp-1",
      senderId: "u2",
      groupId: "crew",
      chatType: ChatType.GROUP,
      contentType: ContentType.TEXT,
      content: encodeUtf8("live group"),
      sendTime: 4100,
      seq: 2,
    });
    engine.handleIncomingWsMessage({
      clientMsgId: "vsc-notif-1",
      serverMsgId: "srv-vsc-notif-1",
      senderId: "system",
      receiverId: "u1",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.TEXT,
      content: encodeUtf8('{"notification":true,"type":"system","title":"notice"}'),
      sendTime: 4200,
      seq: 3,
    });
    await pullSeqRange("g:crew", 1, 1);
    expect(sendDeliveryAck).not.toHaveBeenCalled();

    // 4. markConversationRead (CHAT_READ) 仍正常工作
    await engine.markConversationRead("s:u1:u2");
    expect(sendReadWatermark).toHaveBeenCalledWith("s:u1:u2", 55);
    expect(ackReadSeq).toHaveBeenCalledWith("tok", "s:u1:u2", 55);
    expect(sendDeliveryAck).not.toHaveBeenCalled();
  });

  it("preserves default autoDeliveryAck=true behavior on direct messages when omitted", async () => {
    const sendDeliveryAck = vi.fn();
    const pullMessages = vi.fn().mockResolvedValue([
      {
        conversationId: "s:u1:u2",
        endSeq: 2,
        completed: true,
        messages: [
          makeMsg({
            localId: "srv-def-2",
            conversationId: "s:u1:u2",
            seq: 2,
            serverMsgId: "srv-def-2",
            senderId: "u2",
            receiverId: "u1",
            text: "pulled-default",
          }),
        ],
      },
    ]);

    const engine = new CheeseSyncEngine(
      defaultEndpoints,
      { isConversationActivelyViewed: () => false },
      { cacheStore: new MemoryUserCacheStore() },
    );
    (engine as unknown as {
      ws: { sendDeliveryAck: typeof sendDeliveryAck };
      http: { pullMessages: typeof pullMessages; getUserProfiles: ReturnType<typeof vi.fn> };
      session: SessionState;
    }).ws = { sendDeliveryAck };
    (engine as unknown as {
      http: {
        pullMessages: typeof pullMessages;
        getUserProfiles: ReturnType<typeof vi.fn>;
        listFriends: ReturnType<typeof vi.fn>;
        listIncomingFriendRequests: ReturnType<typeof vi.fn>;
        listOutgoingFriendRequests: ReturnType<typeof vi.fn>;
        listGroups: ReturnType<typeof vi.fn>;
      };
    }).http = {
      pullMessages,
      getUserProfiles: vi.fn().mockResolvedValue([]),
      listFriends: vi.fn().mockResolvedValue([]),
      listIncomingFriendRequests: vi.fn().mockResolvedValue([]),
      listOutgoingFriendRequests: vi.fn().mockResolvedValue([]),
      listGroups: vi.fn().mockResolvedValue([]),
    };
    (engine as unknown as { session: SessionState }).session = {
      userId: "u1",
      token: "tok",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "u1",
      avatarUrl: "",
      loginMode: "token",
    };

    engine.handleIncomingWsMessage({
      clientMsgId: "def-live-1",
      serverMsgId: "srv-def-1",
      senderId: "u2",
      receiverId: "u1",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.TEXT,
      content: encodeUtf8("default live"),
      sendTime: 5000,
      seq: 1,
    });
    expect(sendDeliveryAck).toHaveBeenCalledTimes(1);
    expect(sendDeliveryAck).toHaveBeenLastCalledWith("s:u1:u2", 1);

    const pullSeqRangeDefault = (engine as unknown as {
      pullSeqRange: (conversationId: string, beginSeq: number, endSeq: number) => Promise<MessageRecord[]>;
    }).pullSeqRange.bind(engine);
    await pullSeqRangeDefault("s:u1:u2", 2, 2);
    expect(sendDeliveryAck).toHaveBeenCalledTimes(2);
    expect(sendDeliveryAck).toHaveBeenLastCalledWith("s:u1:u2", 2);

    engine.handleIncomingWsMessage({
      clientMsgId: "def-grp-1",
      serverMsgId: "srv-def-grp-1",
      senderId: "u2",
      groupId: "crew",
      chatType: ChatType.GROUP,
      contentType: ContentType.TEXT,
      content: encodeUtf8("default group"),
      sendTime: 5100,
      seq: 1,
    });
    expect(sendDeliveryAck).toHaveBeenCalledTimes(2);
  });
});

describe("syncEngine R4 remediation (mutations, tombstone, send-status, gaps, peerReadSeq)", () => {
  it("pulls /mutations and revokes cached message even when conversation maxSeq is unchanged", async () => {
    const convId = "s:u1:u2";
    const mutationCalls: string[] = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes(`/api/im/conversations/${encodeURIComponent(convId)}/mutations`)) {
        mutationCalls.push(url);
        return new Response(
          JSON.stringify({
            mutations: [
              {
                mutationId: "mut-1",
                conversationId: convId,
                serverMsgId: "srv-10",
                operatorUserId: "u2",
                operatorName: "Bob",
                targetSenderId: "u2",
                targetSenderName: "Bob",
                revokedAt: 5000,
                mutationVersion: 2,
              },
            ],
            nextCreatedAt: 5000,
            nextMutationId: "mut-1",
            hasMore: false,
          }),
          { status: 200 },
        );
      }
      return new Response("[]", { status: 200 });
    });

    const cache = new MemoryUserCacheStore();
    await cache.save({
      userId: "u1",
      conversations: [
        {
          conversationId: convId,
          conversationType: ChatType.PRIVATE,
          targetId: "u2",
          kind: "direct",
          title: "Bob",
          subtitle: "",
          lastMessagePreview: "secret",
          lastMessageTime: 1000,
          unreadCount: 0,
          pinned: false,
          receiveOpt: 0,
          notification: false,
          readSeq: 10,
          maxSeq: 10,
          peerReadSeq: 0,
          peerDeliveredSeq: 0,
          updatedAt: 1000,
        },
      ],
      messagesByConv: {
        [convId]: [
          makeMsg({
            localId: "srv-10",
            conversationId: convId,
            seq: 10,
            serverMsgId: "srv-10",
            senderId: "u2",
            text: "secret",
          }),
        ],
      },
      conversationCursor: { versionId: "v1", version: 1, idHash: 0 },
      updatedAt: 1000,
    });

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local", wsUrl: "ws://ws.local" },
      {},
      { cacheStore: cache, fetch: fetchMock as unknown as typeof fetch, webSocket: MockEngineWebSocket },
    );
    await engine.start({
      token: "tok-1",
      userId: "u1",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "Alice",
      loginMode: "token",
    });
    // 即使 maxSeq 未变（10 == 10），调用 pullLatestMessages 也会拉取 mutations
    await engine.pullLatestMessages(convId);

    expect(mutationCalls.length).toBeGreaterThanOrEqual(1);
    const msgs = engine.getMessages(convId);
    expect(msgs[0].revoked).toBe(true);
    expect(msgs[0].text).toBe("");
    const conv = engine.getConversations().find((c) => c.conversationId === convId);
    expect(conv?.lastMessagePreview).toBe("撤回了一条消息");
    await engine.stop();
  });

  it("intercepts delayed original message when revoke tombstone arrived first", async () => {
    const convId = "s:u1:u2";
    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local" },
      {},
      { cacheStore: new MemoryUserCacheStore(), webSocket: MockEngineWebSocket },
    );
    (engine as unknown as { session: SessionState }).session = {
      token: "tok-1",
      userId: "u1",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "Alice",
      loginMode: "token",
    };
    engine.ensureConversationRecord(convId);

    // 撤回先到达（本地尚无 srv-99）
    engine.handleRevokeNotify({
      conversationId: convId,
      serverMsgId: "srv-99",
      operatorUserId: "u2",
      operatorName: "Bob",
      targetSenderId: "u2",
      targetSenderName: "Bob",
      revokedAt: 9000,
      mutationVersion: 1,
    });

    // 延迟原消息随后到达
    engine.handleIncomingWsMessage({
      clientMsgId: "c-99",
      serverMsgId: "srv-99",
      senderId: "u2",
      receiverId: "u1",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.TEXT,
      content: encodeUtf8("should stay hidden"),
      sendTime: 8000,
      seq: 99,
    });

    const msg = engine.getMessages(convId).find((m) => m.serverMsgId === "srv-99");
    expect(msg?.revoked).toBe(true);
    expect(msg?.text).toBe("");
    expect(msg?.status).toBe(MessageStatus.REVOKED);
    expect(engine.getConversations().find((c) => c.conversationId === convId)?.lastMessagePreview).toBe("撤回了一条消息");
  });

  it("reconciles broker_accepted pending sends on reconnect (REJECTED exits false success, COMMITTED fills seq, PENDING waits)", async () => {
    const convId = "s:u1:u2";
    const rejectedEvents: Array<{ clientMsgId: string; code: number }> = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.includes(`/api/im/conversations/${encodeURIComponent(convId)}/send-status`)) {
        const body = JSON.parse(String(init?.body ?? "{}")) as { clientMsgIds: string[] };
        expect(body.clientMsgIds).toEqual(expect.arrayContaining(["c-rej", "c-com", "c-pen"]));
        return new Response(
          JSON.stringify({
            conversationId: convId,
            items: [
              { clientMsgId: "c-rej", status: "REJECTED", serverMsgId: "s-rej", errorCode: 2001, rejectedAt: 4000 },
              { clientMsgId: "c-com", status: "COMMITTED", serverMsgId: "s-com", seq: 42 },
              { clientMsgId: "c-pen", status: "PENDING" },
            ],
          }),
          { status: 200 },
        );
      }
      return new Response("[]", { status: 200 });
    });

    const cache = new MemoryUserCacheStore();
    await cache.save({
      userId: "u1",
      conversations: [
        {
          conversationId: convId,
          conversationType: ChatType.PRIVATE,
          targetId: "u2",
          kind: "direct",
          title: "Bob",
          subtitle: "",
          lastMessagePreview: "pending",
          lastMessageTime: 3000,
          unreadCount: 0,
          pinned: false,
          receiveOpt: 0,
          notification: false,
          readSeq: 0,
          maxSeq: 10,
          peerReadSeq: 0,
          peerDeliveredSeq: 0,
          updatedAt: 3000,
        },
      ],
      messagesByConv: {
        [convId]: [
          makeMsg({ localId: "c-rej", conversationId: convId, seq: 0, clientMsgId: "c-rej", serverMsgId: "s-rej", senderId: "u1", deliveryState: "broker_accepted", status: MessageStatus.ACCEPTED, text: "will fail" }),
          makeMsg({ localId: "c-com", conversationId: convId, seq: 0, clientMsgId: "c-com", serverMsgId: "", senderId: "u1", deliveryState: "broker_accepted", status: MessageStatus.ACCEPTED, text: "will commit" }),
          makeMsg({ localId: "c-pen", conversationId: convId, seq: 0, clientMsgId: "c-pen", serverMsgId: "", senderId: "u1", deliveryState: "broker_accepted", status: MessageStatus.ACCEPTED, text: "still pending" }),
        ],
      },
      conversationCursor: { versionId: "v1", version: 1, idHash: 0 },
      updatedAt: 3000,
    });

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local", wsUrl: "ws://ws.local" },
      {
        onMessageSendRejected: (p) => rejectedEvents.push({ clientMsgId: p.clientMsgId, code: p.code }),
      },
      { cacheStore: cache, fetch: fetchMock as unknown as typeof fetch, webSocket: MockEngineWebSocket },
    );
    await engine.start({
      token: "tok-1",
      userId: "u1",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "Alice",
      loginMode: "token",
    });

    const msgs = engine.getMessages(convId);
    const rej = msgs.find((m) => m.clientMsgId === "c-rej");
    const com = msgs.find((m) => m.clientMsgId === "c-com");
    const pen = msgs.find((m) => m.clientMsgId === "c-pen");

    expect(rej?.deliveryState).toBe("failed");
    expect(rej?.status).toBe(MessageStatus.FAILED);
    expect(rej?.errorCode).toBe(2001);
    expect(rejectedEvents).toEqual([{ clientMsgId: "c-rej", code: 2001 }]);

    expect(com?.deliveryState).toBe("committed");
    expect(com?.serverMsgId).toBe("s-com");
    expect(com?.seq).toBe(42);

    expect(pen?.deliveryState).toBe("broker_accepted");
    await engine.stop();
  });

  it("repairs internal seq gaps [1, 100, 102] and keeps lastMessage preview monotonic on late older messages", async () => {
    const convId = "s:u1:u2";
    const pulledRanges: Array<{ beginSeq: number; endSeq: number }> = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.includes("/api/im/conversations/sync/pull")) {
        const body = JSON.parse(String(init?.body ?? "{}")) as {
          ranges: Array<{ conversationId: string; beginSeq: number; endSeq: number }>;
        };
        const r = body.ranges[0];
        pulledRanges.push({ beginSeq: r.beginSeq, endSeq: r.endSeq });
        const messages =
          r.beginSeq === 101 && r.endSeq === 101
            ? [
                {
                  seq: 101,
                  clientMsgId: "c-101",
                  serverMsgId: "srv-101",
                  senderId: "u2",
                  receiverId: "u1",
                  contentType: ContentType.TEXT,
                  chatType: ChatType.PRIVATE,
                  content: btoa("gap-101"),
                  sendTime: 1010,
                  createTime: 1010,
                  status: MessageStatus.DELIVERED,
                },
              ]
            : [];
        return new Response(
          JSON.stringify({
            conversations: [{ conversationId: convId, endSeq: r.endSeq, completed: true, messages }],
          }),
          { status: 200 },
        );
      }
      if (url.includes("/mutations")) {
        return new Response(JSON.stringify({ mutations: [], nextCreatedAt: 0, nextMutationId: "", hasMore: false }), { status: 200 });
      }
      return new Response("[]", { status: 200 });
    });

    const cache = new MemoryUserCacheStore();
    await cache.save({
      userId: "u1",
      conversations: [
        {
          conversationId: convId,
          conversationType: ChatType.PRIVATE,
          targetId: "u2",
          kind: "direct",
          title: "Bob",
          subtitle: "",
          lastMessagePreview: "latest-102",
          lastMessageTime: 1020,
          unreadCount: 0,
          pinned: false,
          receiveOpt: 0,
          notification: false,
          readSeq: 102,
          maxSeq: 102,
          peerReadSeq: 0,
          peerDeliveredSeq: 0,
          updatedAt: 1020,
        },
      ],
      messagesByConv: {
        [convId]: [
          makeMsg({ localId: "srv-1", conversationId: convId, seq: 1, serverMsgId: "srv-1", senderId: "u2", text: "m1", sendTime: 10 }),
          makeMsg({ localId: "srv-100", conversationId: convId, seq: 100, serverMsgId: "srv-100", senderId: "u2", text: "m100", sendTime: 1000 }),
          makeMsg({ localId: "srv-102", conversationId: convId, seq: 102, serverMsgId: "srv-102", senderId: "u2", text: "latest-102", sendTime: 1020 }),
        ],
      },
      conversationCursor: { versionId: "v1", version: 1, idHash: 0 },
      updatedAt: 1020,
    });

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local", wsUrl: "ws://ws.local" },
      {},
      { cacheStore: cache, fetch: fetchMock as unknown as typeof fetch, webSocket: MockEngineWebSocket },
    );
    await engine.start({
      token: "tok-1",
      userId: "u1",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "Alice",
      loginMode: "token",
    });

    await engine.pullLatestMessages(convId);
    expect(pulledRanges).toContainEqual({ beginSeq: 2, endSeq: 99 });
    expect(pulledRanges).toContainEqual({ beginSeq: 101, endSeq: 101 });
    expect(engine.getMessages(convId).some((m) => m.seq === 101)).toBe(true);

    // 迟到旧消息（seq=50 < 102）不得回退会话预览与时间
    engine.handleIncomingWsMessage({
      clientMsgId: "c-50",
      serverMsgId: "srv-50",
      senderId: "u2",
      receiverId: "u1",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.TEXT,
      content: encodeUtf8("stale-50"),
      sendTime: 500,
      seq: 50,
    });
    const conv = engine.getConversations().find((c) => c.conversationId === convId);
    expect(conv?.lastMessagePreview).toBe("latest-102");
    expect(conv?.lastMessageTime).toBe(1020);
    await engine.stop();
  });

  it("recovers and monotonically merges peerReadSeq from /read-snapshots advancing outgoing messages to read", async () => {
    const convId = "s:u1:u2";
    let snapshotPeerReadSeq = 8;
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes("/api/im/conversations/sync/incremental")) {
        return new Response(
          JSON.stringify({ versionId: "v1", version: 1, idHash: 0, full: false, insert: [], update: [], delete: [] }),
          { status: 200 },
        );
      }
      if (url.includes("/api/im/conversations/read-snapshots")) {
        return new Response(
          JSON.stringify([
            {
              conversationId: convId,
              readSeq: 5,
              maxSeq: 10,
              unreadCount: 0,
              peerDeliveredSeq: 9,
              peerReadSeq: snapshotPeerReadSeq,
            },
          ]),
          { status: 200 },
        );
      }
      if (url.includes("/api/im/conversations/max-seqs")) {
        return new Response(JSON.stringify([{ conversationId: convId, maxSeq: 10 }]), { status: 200 });
      }
      if (url.includes("/mutations")) {
        return new Response(JSON.stringify({ mutations: [], nextCreatedAt: 0, nextMutationId: "", hasMore: false }), { status: 200 });
      }
      return new Response("[]", { status: 200 });
    });

    const cache = new MemoryUserCacheStore();
    await cache.save({
      userId: "u1",
      conversations: [
        {
          conversationId: convId,
          conversationType: ChatType.PRIVATE,
          targetId: "u2",
          kind: "direct",
          title: "Bob",
          subtitle: "",
          lastMessagePreview: "hi",
          lastMessageTime: 1000,
          unreadCount: 0,
          pinned: false,
          receiveOpt: 0,
          notification: false,
          readSeq: 5,
          maxSeq: 10,
          peerReadSeq: 0,
          peerDeliveredSeq: 0,
          updatedAt: 1000,
        },
      ],
      messagesByConv: {
        [convId]: [
          makeMsg({ localId: "m-8", conversationId: convId, seq: 8, serverMsgId: "srv-8", senderId: "u1", deliveryState: "committed", text: "msg8" }),
          makeMsg({ localId: "m-9", conversationId: convId, seq: 9, serverMsgId: "srv-9", senderId: "u1", deliveryState: "committed", text: "msg9" }),
        ],
      },
      conversationCursor: { versionId: "v1", version: 1, idHash: 0 },
      updatedAt: 1000,
    });

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local", wsUrl: "ws://ws.local" },
      {},
      { cacheStore: cache, fetch: fetchMock as unknown as typeof fetch, webSocket: MockEngineWebSocket },
    );
    await engine.start({
      token: "tok-1",
      userId: "u1",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "Alice",
      loginMode: "token",
    });

    expect(engine.getConversations().find((c) => c.conversationId === convId)?.peerReadSeq).toBe(8);
    expect(engine.getMessages(convId).find((m) => m.seq === 8)?.deliveryState).toBe("read");
    expect(engine.getMessages(convId).find((m) => m.seq === 9)?.deliveryState).toBe("delivered");

    // 单调性：服务端返回更小的 peerReadSeq=3 时不得回退本地水位 8
    snapshotPeerReadSeq = 3;
    await engine.bootstrapHttp();
    expect(engine.getConversations().find((c) => c.conversationId === convId)?.peerReadSeq).toBe(8);
    await engine.stop();
  });

  it("chunks pending send-status queries into batches of <= 100", async () => {
    const convId = "s:u1:u2";
    const batchSizes: number[] = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.includes(`/api/im/conversations/${encodeURIComponent(convId)}/send-status`)) {
        const body = JSON.parse(String(init?.body ?? "{}")) as { clientMsgIds: string[] };
        batchSizes.push(body.clientMsgIds.length);
        return new Response(JSON.stringify({ conversationId: convId, items: [] }), { status: 200 });
      }
      return new Response("[]", { status: 200 });
    });

    const pendingMessages = Array.from({ length: 125 }, (_, i) =>
      makeMsg({
        localId: `c-${i}`,
        conversationId: convId,
        seq: 0,
        clientMsgId: `c-${i}`,
        serverMsgId: "",
        senderId: "u1",
        deliveryState: "broker_accepted",
        status: MessageStatus.ACCEPTED,
        text: `pending-${i}`,
        sendTime: i + 1,
      }),
    );

    const cache = new MemoryUserCacheStore();
    await cache.save({
      userId: "u1",
      conversations: [
        {
          conversationId: convId,
          conversationType: ChatType.PRIVATE,
          targetId: "u2",
          kind: "direct",
          title: "Bob",
          subtitle: "",
          lastMessagePreview: "pending",
          lastMessageTime: 125,
          unreadCount: 0,
          pinned: false,
          receiveOpt: 0,
          notification: false,
          readSeq: 0,
          maxSeq: 10,
          peerReadSeq: 0,
          peerDeliveredSeq: 0,
          updatedAt: 125,
        },
      ],
      messagesByConv: { [convId]: pendingMessages },
      conversationCursor: { versionId: "v1", version: 1, idHash: 0 },
      updatedAt: 125,
    });

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local", wsUrl: "ws://ws.local" },
      {},
      { cacheStore: cache, fetch: fetchMock as unknown as typeof fetch, webSocket: MockEngineWebSocket },
    );
    await engine.start({
      token: "tok-1",
      userId: "u1",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "Alice",
      loginMode: "token",
    });

    expect(batchSizes).toEqual([100, 25]);
    await engine.stop();
  });

  it("redacts onIncomingMessage payload when revoke tombstone arrived first", () => {
    const convId = "s:u1:u2";
    const incoming: MessageRecord[] = [];
    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local" },
      { onIncomingMessage: (_cid, msg) => incoming.push(msg) },
      { cacheStore: new MemoryUserCacheStore(), webSocket: MockEngineWebSocket },
    );
    (engine as unknown as { session: SessionState }).session = {
      token: "tok-1",
      userId: "u1",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "Alice",
      loginMode: "token",
    };
    engine.ensureConversationRecord(convId);

    engine.handleRevokeNotify({
      conversationId: convId,
      serverMsgId: "srv-123",
      operatorUserId: "u2",
      operatorName: "Bob",
      targetSenderId: "u2",
      targetSenderName: "Bob",
      revokedAt: 9000,
      mutationVersion: 1,
    });
    engine.handleIncomingWsMessage({
      clientMsgId: "c-123",
      serverMsgId: "srv-123",
      senderId: "u2",
      receiverId: "u1",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.TEXT,
      content: encodeUtf8("top secret"),
      sendTime: 8000,
      seq: 123,
    });

    expect(incoming).toHaveLength(1);
    expect(incoming[0].revoked).toBe(true);
    expect(incoming[0].text).toBe("");
    expect(incoming[0].status).toBe(MessageStatus.REVOKED);
  });

  it("applies revoke tombstone when pending send resolves COMMITTED", async () => {
    const convId = "s:u1:u2";
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes(`/api/im/conversations/${encodeURIComponent(convId)}/send-status`)) {
        return new Response(
          JSON.stringify({
            conversationId: convId,
            items: [{ clientMsgId: "c-rev", status: "COMMITTED", serverMsgId: "s-rev", seq: 55 }],
          }),
          { status: 200 },
        );
      }
      return new Response("[]", { status: 200 });
    });

    const cache = new MemoryUserCacheStore();
    await cache.save({
      userId: "u1",
      conversations: [
        {
          conversationId: convId,
          conversationType: ChatType.PRIVATE,
          targetId: "u2",
          kind: "direct",
          title: "Bob",
          subtitle: "",
          lastMessagePreview: "pending",
          lastMessageTime: 1000,
          unreadCount: 0,
          pinned: false,
          receiveOpt: 0,
          notification: false,
          readSeq: 0,
          maxSeq: 10,
          peerReadSeq: 0,
          peerDeliveredSeq: 0,
          updatedAt: 1000,
        },
      ],
      messagesByConv: {
        [convId]: [
          makeMsg({ localId: "c-rev", conversationId: convId, seq: 0, clientMsgId: "c-rev", serverMsgId: "", senderId: "u1", deliveryState: "broker_accepted", status: MessageStatus.ACCEPTED, text: "will be revoked" }),
        ],
      },
      conversationCursor: { versionId: "v1", version: 1, idHash: 0 },
      revokeTombstones: {
        "s-rev": {
          conversationId: convId,
          serverMsgId: "s-rev",
          operatorUserId: "u1",
          operatorName: "Alice",
          targetSenderId: "u1",
          targetSenderName: "Alice",
          revokedAt: 2000,
          mutationVersion: 2,
        },
      },
      updatedAt: 1000,
    });

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local", wsUrl: "ws://ws.local" },
      {},
      { cacheStore: cache, fetch: fetchMock as unknown as typeof fetch, webSocket: MockEngineWebSocket },
    );
    await engine.start({
      token: "tok-1",
      userId: "u1",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "Alice",
      loginMode: "token",
    });

    const msg = engine.getMessages(convId).find((m) => m.clientMsgId === "c-rev");
    expect(msg?.serverMsgId).toBe("s-rev");
    expect(msg?.seq).toBe(55);
    expect(msg?.revoked).toBe(true);
    expect(msg?.text).toBe("");
    expect(msg?.status).toBe(MessageStatus.REVOKED);
    expect(engine.getConversations().find((c) => c.conversationId === convId)?.maxSeq).toBe(55);
    await engine.stop();
  });

  it("paginates wide gaps (>40) and does not re-pull covered empty seq holes", async () => {
    const convId = "s:u1:u2";
    const pulledRanges: Array<{ beginSeq: number; endSeq: number }> = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.includes("/api/im/conversations/sync/pull")) {
        const body = JSON.parse(String(init?.body ?? "{}")) as {
          ranges: Array<{ conversationId: string; beginSeq: number; endSeq: number }>;
        };
        const r = body.ranges[0];
        pulledRanges.push({ beginSeq: r.beginSeq, endSeq: r.endSeq });
        if (r.beginSeq === 2 && r.endSeq === 99) {
          return new Response(
            JSON.stringify({
              conversations: [{ conversationId: convId, endSeq: 41, completed: false, messages: [] }],
            }),
            { status: 200 },
          );
        }
        return new Response(
          JSON.stringify({
            conversations: [{ conversationId: convId, endSeq: r.endSeq, completed: true, messages: [] }],
          }),
          { status: 200 },
        );
      }
      if (url.includes("/mutations")) {
        return new Response(JSON.stringify({ mutations: [], nextCreatedAt: 0, nextMutationId: "", hasMore: false }), { status: 200 });
      }
      return new Response("[]", { status: 200 });
    });

    const cache = new MemoryUserCacheStore();
    await cache.save({
      userId: "u1",
      conversations: [
        {
          conversationId: convId,
          conversationType: ChatType.PRIVATE,
          targetId: "u2",
          kind: "direct",
          title: "Bob",
          subtitle: "",
          lastMessagePreview: "latest-100",
          lastMessageTime: 1000,
          unreadCount: 0,
          pinned: false,
          receiveOpt: 0,
          notification: false,
          readSeq: 100,
          maxSeq: 100,
          peerReadSeq: 0,
          peerDeliveredSeq: 0,
          updatedAt: 1000,
        },
      ],
      messagesByConv: {
        [convId]: [
          makeMsg({ localId: "srv-1", conversationId: convId, seq: 1, serverMsgId: "srv-1", senderId: "u2", text: "m1", sendTime: 10 }),
          makeMsg({ localId: "srv-100", conversationId: convId, seq: 100, serverMsgId: "srv-100", senderId: "u2", text: "m100", sendTime: 1000 }),
        ],
      },
      conversationCursor: { versionId: "v1", version: 1, idHash: 0 },
      updatedAt: 1000,
    });

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local", wsUrl: "ws://ws.local" },
      {},
      { cacheStore: cache, fetch: fetchMock as unknown as typeof fetch, webSocket: MockEngineWebSocket },
    );
    await engine.start({
      token: "tok-1",
      userId: "u1",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "Alice",
      loginMode: "token",
    });

    await engine.pullLatestMessages(convId);
    expect(pulledRanges).toEqual([
      { beginSeq: 2, endSeq: 99 },
      { beginSeq: 42, endSeq: 99 },
    ]);

    // 再次调用不得重复拉取已确认覆盖的空洞 2..99
    await engine.pullLatestMessages(convId);
    expect(pulledRanges).toHaveLength(2);
    await engine.stop();
  });

  it("pulls latest messages when existing cache has only unsequenced (seq=0) messages", async () => {
    const convId = "s:u1:u2";
    const pulledRanges: Array<{ beginSeq: number; endSeq: number }> = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.includes("/api/im/conversations/sync/pull")) {
        const body = JSON.parse(String(init?.body ?? "{}")) as {
          ranges: Array<{ conversationId: string; beginSeq: number; endSeq: number }>;
        };
        pulledRanges.push({ beginSeq: body.ranges[0].beginSeq, endSeq: body.ranges[0].endSeq });
        return new Response(
          JSON.stringify({
            conversations: [{ conversationId: convId, endSeq: 12, completed: true, messages: [] }],
          }),
          { status: 200 },
        );
      }
      if (url.includes("/mutations")) {
        return new Response(JSON.stringify({ mutations: [], nextCreatedAt: 0, nextMutationId: "", hasMore: false }), { status: 200 });
      }
      return new Response("[]", { status: 200 });
    });

    const cache = new MemoryUserCacheStore();
    await cache.save({
      userId: "u1",
      conversations: [
        {
          conversationId: convId,
          conversationType: ChatType.PRIVATE,
          targetId: "u2",
          kind: "direct",
          title: "Bob",
          subtitle: "",
          lastMessagePreview: "pending",
          lastMessageTime: 1000,
          unreadCount: 0,
          pinned: false,
          receiveOpt: 0,
          notification: false,
          readSeq: 0,
          maxSeq: 12,
          peerReadSeq: 0,
          peerDeliveredSeq: 0,
          updatedAt: 1000,
        },
      ],
      messagesByConv: {
        [convId]: [
          makeMsg({ localId: "c-0", conversationId: convId, seq: 0, clientMsgId: "c-0", serverMsgId: "", senderId: "u1", deliveryState: "broker_accepted", status: MessageStatus.ACCEPTED, text: "unseq" }),
        ],
      },
      conversationCursor: { versionId: "v1", version: 1, idHash: 0 },
      updatedAt: 1000,
    });

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://api.local", wsUrl: "ws://ws.local" },
      {},
      { cacheStore: cache, fetch: fetchMock as unknown as typeof fetch, webSocket: MockEngineWebSocket },
    );
    await engine.start({
      token: "tok-1",
      userId: "u1",
      deviceId: "web-1",
      platformId: PlatformType.WEB,
      nickname: "Alice",
      loginMode: "token",
    });

    await engine.pullLatestMessages(convId);
    expect(pulledRanges).toEqual([{ beginSeq: 1, endSeq: 12 }]);
    await engine.stop();
  });

  it("caps revokeTombstones in MemoryUserCacheStore trimSnapshot", async () => {
    const cache = new MemoryUserCacheStore();
    const tombstones: Record<string, {
      conversationId: string;
      serverMsgId: string;
      operatorUserId: string;
      operatorName: string;
      targetSenderId: string;
      targetSenderName: string;
      revokedAt: number;
      mutationVersion: number;
    }> = {};
    for (let i = 0; i < 2050; i += 1) {
      tombstones[`srv-${i}`] = {
        conversationId: "s:u1:u2",
        serverMsgId: `srv-${i}`,
        operatorUserId: "u2",
        operatorName: "Bob",
        targetSenderId: "u2",
        targetSenderName: "Bob",
        revokedAt: i,
        mutationVersion: 1,
      };
    }
    await cache.save({
      userId: "u1",
      conversations: [],
      messagesByConv: {},
      conversationCursor: { versionId: "", version: 0, idHash: 0 },
      revokeTombstones: tombstones,
      updatedAt: 1000,
    });
    const loaded = await cache.load("u1");
    expect(Object.keys(loaded?.revokeTombstones ?? {})).toHaveLength(2000);
    expect(loaded?.revokeTombstones?.["srv-2049"]).toBeDefined();
    expect(loaded?.revokeTombstones?.["srv-0"]).toBeUndefined();
  });
});
