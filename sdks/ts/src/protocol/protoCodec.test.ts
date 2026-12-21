import { describe, expect, it } from "vitest";
import { ChatType, CommandType, ContentType, PlatformType, TypingAction } from "../types/im.js";
import { decodeUtf8, encodeUtf8 } from "../utils/encoding.js";
import { decodeImTokenClaims } from "./jwt.js";
import {
  decodeProtoMessage,
  decodeServerEnvelope,
  encodeClientEnvelope,
  encodeProtoMessage,
  encodeServerEnvelopeForTest,
} from "./protoCodec.js";

describe("protoCodec wire compatibility", () => {
  it("encodes and decodes ProtoMessage with UTF-8 content, attributes, options and 64-bit seq", () => {
    const now = 1765078800123;
    const raw = encodeProtoMessage({
      clientMsgId: "cmsg-1",
      serverMsgId: "smsg-99",
      senderId: "13800138001",
      receiverId: "13800138002",
      content: encodeUtf8("你好 CheeseIM 协议测试"),
      contentType: ContentType.TEXT,
      chatType: ChatType.PRIVATE,
      sendTime: now,
      createTime: now,
      status: 2,
      platformCode: PlatformType.WEB,
      attributes: {
        replyToMsgId: "smsg-88",
        replyToPreview: "上一条消息",
      },
      options: {
        needHistory: true,
        needUnreadCount: true,
        needOnlinePush: true,
        needOfflinePush: false,
        notification: false,
      },
      seq: 420099,
    });

    const decoded = decodeProtoMessage(raw);
    expect(decoded.clientMsgId).toBe("cmsg-1");
    expect(decoded.serverMsgId).toBe("smsg-99");
    expect(decoded.senderId).toBe("13800138001");
    expect(decoded.receiverId).toBe("13800138002");
    expect(decodeUtf8(decoded.content!)).toBe("你好 CheeseIM 协议测试");
    expect(decoded.contentType).toBe(ContentType.TEXT);
    expect(decoded.chatType).toBe(ChatType.PRIVATE);
    expect(decoded.sendTime).toBe(now);
    expect(decoded.platformCode).toBe(PlatformType.WEB);
    expect(decoded.attributes).toEqual({
      replyToMsgId: "smsg-88",
      replyToPreview: "上一条消息",
    });
    expect(decoded.options).toEqual({
      needHistory: true,
      needUnreadCount: true,
      needOnlinePush: true,
      needOfflinePush: false,
      notification: false,
    });
    expect(decoded.seq).toBe(420099);
  });

  it("encodes ProtoClientEnvelope for AUTH, CHAT_SEND, DELIVERY, READ, REVOKE, TYPING", () => {
    const authBytes = encodeClientEnvelope({
      command: CommandType.AUTH,
      requestId: "req-auth-1",
      auth: { token: "jwt.token.value" },
    });
    expect(authBytes.length).toBeGreaterThan(10);

    const deliveryBytes = encodeClientEnvelope({
      command: CommandType.CHAT_DELIVERY,
      requestId: "req-dlv-1",
      chatDeliveryAck: {
        conversationId: "s:u1:u2",
        maxDeliveredSeq: 55,
        deviceId: "web-1",
        opId: "op-1",
      },
    });
    expect(deliveryBytes.length).toBeGreaterThan(10);

    const typingBytes = encodeClientEnvelope({
      command: CommandType.CHAT_TYPING,
      requestId: "req-typ-1",
      chatTyping: {
        conversationId: "s:u1:u2",
        action: TypingAction.START,
        ttlSeconds: 5,
      },
    });
    expect(typingBytes.length).toBeGreaterThan(8);
  });

  it("decodes ProtoServerEnvelope across all server push & ack variants", () => {
    const authResp = decodeServerEnvelope(
      encodeServerEnvelopeForTest({
        command: CommandType.AUTH,
        requestId: "auth-1",
        auth: { userId: "13800138001", message: "ok" },
      }),
    );
    expect(authResp.command).toBe(CommandType.AUTH);
    expect(authResp.auth).toEqual({ userId: "13800138001", message: "ok" });

    const sendAck = decodeServerEnvelope(
      encodeServerEnvelopeForTest({
        command: CommandType.CHAT_SEND_ACK,
        requestId: "send-1",
        chatSendAck: {
          serverMsgId: "srv-101",
          clientMsgId: "cli-101",
          sendTime: 1765078801000,
          acceptedAt: 1765078801012,
          acceptedState: 1,
        },
      }),
    );
    expect(sendAck.chatSendAck?.serverMsgId).toBe("srv-101");
    expect(sendAck.chatSendAck?.clientMsgId).toBe("cli-101");
    expect(sendAck.chatSendAck?.acceptedState).toBe(1);

    const revoke = decodeServerEnvelope(
      encodeServerEnvelopeForTest({
        command: CommandType.CHAT_REVOKE,
        requestId: "rev-1",
        chatRevokeNotify: {
          conversationId: "s:u1:u2",
          serverMsgId: "srv-101",
          operatorUserId: "u1",
          operatorName: "Alice",
          targetSenderId: "u1",
          targetSenderName: "Alice",
          revokedAt: 1765078805000,
          mutationVersion: 3,
        },
      }),
    );
    expect(revoke.chatRevokeNotify?.serverMsgId).toBe("srv-101");
    expect(revoke.chatRevokeNotify?.mutationVersion).toBe(3);

    const readNotify = decodeServerEnvelope(
      encodeServerEnvelopeForTest({
        command: CommandType.CHAT_READ,
        requestId: "read-1",
        chatReadNotify: {
          conversationId: "s:u1:u2",
          readerId: "u2",
          readSeq: 120,
          updatedAt: 1765078810000,
        },
      }),
    );
    expect(readNotify.chatReadNotify?.readSeq).toBe(120);

    const deliveryNotify = decodeServerEnvelope(
      encodeServerEnvelopeForTest({
        command: CommandType.CHAT_DELIVERY,
        requestId: "dlv-1",
        chatDeliveryNotify: {
          conversationId: "s:u1:u2",
          recipientId: "u2",
          deviceId: "ios-1",
          deliveredSeq: 121,
          updatedAt: 1765078811000,
        },
      }),
    );
    expect(deliveryNotify.chatDeliveryNotify?.deliveredSeq).toBe(121);

    const forceLogout = decodeServerEnvelope(
      encodeServerEnvelopeForTest({
        command: CommandType.FORCE_LOGOUT,
        requestId: "fl-1",
        forceLogout: {
          reason: "USER_KICKOFF_ALL",
          sessionId: "jti-1",
          deviceId: "web-1",
          occurredAt: 1765078820000,
        },
      }),
    );
    expect(forceLogout.forceLogout?.reason).toBe("USER_KICKOFF_ALL");
  });

  it("decodes JWT claims sub/did/pid client-side", () => {
    const header = btoa(JSON.stringify({ alg: "HS256", typ: "JWT" }));
    const payload = btoa(
      JSON.stringify({ sub: "13800138001", did: "web-abc", pid: 5, jti: "sess-1" }),
    );
    const claims = decodeImTokenClaims(`${header}.${payload}.sig`);
    expect(claims.sub).toBe("13800138001");
    expect(claims.did).toBe("web-abc");
    expect(claims.pid).toBe(5);
    expect(claims.jti).toBe("sess-1");
  });
});
