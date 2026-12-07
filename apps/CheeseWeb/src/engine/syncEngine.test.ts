import { describe, expect, it } from "vitest";
import { ChatType, ContentType, ControlEventType, MessageStatus, type ConversationRecord, type MessageRecord } from "../types/im";
import { CheeseSyncEngine, mergeConversationMessages, sortConversations } from "./syncEngine";
import { defaultEndpoints } from "./storage";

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
});
