import { describe, expect, it } from "vitest";
import {
  ChatType,
  ContentType,
  ControlEventType,
  MessageStatus,
  type ConversationRecord,
  type EndpointConfig,
  type MessageRecord,
} from "../types/im.js";
import { CheeseSyncEngine, mergeConversationMessages, sortConversations } from "./syncEngine.js";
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

    engine.applyControlEvent({
      eventId: "ev-1",
      cursor: 1,
      conversationId: "s:u1:u2",
      type: ControlEventType.MESSAGE_REVOKED,
      createdAt: 2100,
      expiresAt: 0,
      revoke: {
        conversationId: "s:u1:u2",
        serverMsgId: "srv-9",
        operatorUserId: "u1",
        operatorName: "u1",
        targetSenderId: "u1",
        targetSenderName: "u1",
        revokedAt: 2100,
        mutationVersion: 1,
      },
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

  it("marks group dismissed when send fails with 群当前不可用", async () => {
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
      throw new Error("群当前不可用");
    };

    await expect(engine.sendTextMessage("g:g_stale", "hello")).rejects.toThrow("群当前不可用");
    const staleConv = engine.getConversations().find((c) => c.conversationId === "g:g_stale");
    expect(staleConv?.dismissed).toBe(true);
    expect(staleConv?.lastMessagePreview).toBe("该群聊已解散");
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
