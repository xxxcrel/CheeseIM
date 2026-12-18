/**
 * CheeseIM 二进制 Protobuf Wire 编解码器。
 * 字段编号与 wire type 严格对齐 server/common/common-api/src/main/proto/message_protocol.proto。
 */

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder("utf-8");

const WIRE_VARINT = 0;
const WIRE_FIXED64 = 1;
const WIRE_LEN = 2;
const WIRE_FIXED32 = 5;

export interface ProtoMessageOptionsPayload {
  needHistory?: boolean;
  needConversation?: boolean;
  needUnreadCount?: boolean;
  needOnlinePush?: boolean;
  needOfflinePush?: boolean;
  senderSync?: boolean;
  notification?: boolean;
  needLastMessage?: boolean;
}

export interface ProtoMessagePayload {
  clientMsgId?: string;
  serverMsgId?: string;
  senderId?: string;
  receiverId?: string;
  groupId?: string;
  content?: Uint8Array;
  contentType?: number;
  chatType?: number;
  sendTime?: number;
  createTime?: number;
  status?: number;
  platformCode?: number;
  attributes?: Record<string, string>;
  uniqueId?: string;
  source?: number;
  options?: ProtoMessageOptionsPayload;
  seq?: number;
}

export interface ProtoAuthRequestPayload {
  token: string;
}

export interface ProtoAuthResponsePayload {
  userId: string;
  message: string;
}

export interface ProtoConnectResponsePayload {
  connId: string;
  message: string;
}

export interface ProtoHeartbeatResponsePayload {
  message: string;
}

export interface ProtoErrorResponsePayload {
  code: number;
  message: string;
}

export interface ProtoChatSendAckPayload {
  serverMsgId: string;
  clientMsgId: string;
  sendTime: number;
  acceptedAt: number;
  acceptedState: number;
}

export interface ProtoChatDeliveryAckCommandPayload {
  conversationId: string;
  maxDeliveredSeq: number;
  deviceId: string;
  opId: string;
}

export interface ProtoChatDeliveryNotifyPayload {
  conversationId: string;
  recipientId: string;
  deviceId: string;
  deliveredSeq: number;
  updatedAt: number;
}

export interface ProtoChatReadCommandPayload {
  conversationId: string;
  readSeq: number;
  deviceId: string;
  opId: string;
}

export interface ProtoChatReadNotifyPayload {
  conversationId: string;
  readerId: string;
  readSeq: number;
  updatedAt: number;
}

export interface ProtoChatRevokeCommandPayload {
  conversationId: string;
  serverMsgId: string;
  opId: string;
  reason?: string;
}

export interface ProtoChatRevokeNotifyPayload {
  conversationId: string;
  serverMsgId: string;
  operatorUserId: string;
  operatorName: string;
  targetSenderId: string;
  targetSenderName: string;
  revokedAt: number;
  mutationVersion: number;
}

export interface ProtoChatTypingCommandPayload {
  conversationId: string;
  action: number;
  ttlSeconds: number;
}

export interface ProtoChatTypingNotifyPayload {
  conversationId: string;
  senderId: string;
  action: number;
  expiresAt: number;
}

export interface ProtoForceLogoutNotifyPayload {
  reason: string;
  sessionId: string;
  deviceId: string;
  occurredAt: number;
}

export interface ProtoServerGoawayNotifyPayload {
  reason: number;
  reconnectDelayMinMs: number;
  reconnectDelayMaxMs: number;
  deadlineInMs: number;
  endpointHints: string[];
}

export interface ProtoClientEnvelope {
  command: number;
  requestId: string;
  auth?: ProtoAuthRequestPayload;
  chatMessage?: ProtoMessagePayload;
  chatRead?: ProtoChatReadCommandPayload;
  chatRevoke?: ProtoChatRevokeCommandPayload;
  chatTyping?: ProtoChatTypingCommandPayload;
  chatDeliveryAck?: ProtoChatDeliveryAckCommandPayload;
}

export interface ProtoServerEnvelope {
  command: number;
  requestId: string;
  connect?: ProtoConnectResponsePayload;
  auth?: ProtoAuthResponsePayload;
  heartbeat?: ProtoHeartbeatResponsePayload;
  chatSendAck?: ProtoChatSendAckPayload;
  chatMessage?: ProtoMessagePayload;
  error?: ProtoErrorResponsePayload;
  chatReadNotify?: ProtoChatReadNotifyPayload;
  chatRevokeNotify?: ProtoChatRevokeNotifyPayload;
  forceLogout?: ProtoForceLogoutNotifyPayload;
  chatTypingNotify?: ProtoChatTypingNotifyPayload;
  chatDeliveryNotify?: ProtoChatDeliveryNotifyPayload;
  serverGoaway?: ProtoServerGoawayNotifyPayload;
}

class BinaryWriter {
  private buf: number[] = [];

  writeTag(fieldNumber: number, wireType: number): void {
    this.writeVarintUint((fieldNumber << 3) | wireType);
  }

  writeVarintUint(value: number): void {
    let v = value >>> 0;
    while (v >= 0x80) {
      this.buf.push((v & 0x7f) | 0x80);
      v >>>= 7;
    }
    this.buf.push(v);
  }

  writeVarintInt64(value: number): void {
    if (!Number.isFinite(value)) return;
    let v = BigInt.asUintN(64, BigInt(Math.trunc(value)));
    while (v >= 0x80n) {
      this.buf.push(Number((v & 0x7fn) | 0x80n));
      v >>= 7n;
    }
    this.buf.push(Number(v));
  }

  writeInt32(fieldNumber: number, value: number | undefined): void {
    if (value === undefined || value === 0) return;
    this.writeTag(fieldNumber, WIRE_VARINT);
    this.writeVarintInt64(value);
  }

  writeInt64(fieldNumber: number, value: number | undefined): void {
    if (value === undefined || value === 0) return;
    this.writeTag(fieldNumber, WIRE_VARINT);
    this.writeVarintInt64(value);
  }

  writeOptionalBool(fieldNumber: number, value: boolean | undefined): void {
    if (value === undefined) return;
    this.writeTag(fieldNumber, WIRE_VARINT);
    this.buf.push(value ? 1 : 0);
  }

  writeString(fieldNumber: number, value: string | undefined): void {
    if (!value) return;
    const encoded = textEncoder.encode(value);
    this.writeBytes(fieldNumber, encoded);
  }

  writeBytes(fieldNumber: number, value: Uint8Array | undefined): void {
    if (!value || value.length === 0) return;
    this.writeTag(fieldNumber, WIRE_LEN);
    this.writeVarintUint(value.length);
    for (let i = 0; i < value.length; i++) {
      this.buf.push(value[i]);
    }
  }

  writeMessage(fieldNumber: number, encoded: Uint8Array): void {
    this.writeTag(fieldNumber, WIRE_LEN);
    this.writeVarintUint(encoded.length);
    for (let i = 0; i < encoded.length; i++) {
      this.buf.push(encoded[i]);
    }
  }

  finish(): Uint8Array {
    return new Uint8Array(this.buf);
  }
}

class BinaryReader {
  private pos = 0;
  private readonly view: Uint8Array;

  constructor(bytes: Uint8Array) {
    this.view = bytes;
  }

  eof(): boolean {
    return this.pos >= this.view.length;
  }

  readTag(): { fieldNumber: number; wireType: number } {
    const tag = Number(this.readVarintBigInt());
    return {
      fieldNumber: tag >>> 3,
      wireType: tag & 0x07,
    };
  }

  readVarintBigInt(): bigint {
    let result = 0n;
    let shift = 0n;
    while (this.pos < this.view.length) {
      const byte = BigInt(this.view[this.pos++]);
      result |= (byte & 0x7fn) << shift;
      if ((byte & 0x80n) === 0n) {
        return result;
      }
      shift += 7n;
      if (shift > 63n) {
        throw new Error("Protobuf varint overflow");
      }
    }
    throw new Error("Unexpected EOF while reading varint");
  }

  readInt32(): number {
    return Number(BigInt.asIntN(32, this.readVarintBigInt()));
  }

  readInt64(): number {
    return Number(BigInt.asIntN(64, this.readVarintBigInt()));
  }

  readBool(): boolean {
    return this.readVarintBigInt() !== 0n;
  }

  readBytes(): Uint8Array {
    const len = Number(this.readVarintBigInt());
    if (len < 0 || this.pos + len > this.view.length) {
      throw new Error("Unexpected EOF while reading length-delimited field");
    }
    const slice = this.view.slice(this.pos, this.pos + len);
    this.pos += len;
    return slice;
  }

  readString(): string {
    return textDecoder.decode(this.readBytes());
  }

  skipField(wireType: number): void {
    switch (wireType) {
      case WIRE_VARINT:
        this.readVarintBigInt();
        break;
      case WIRE_FIXED64:
        this.pos += 8;
        break;
      case WIRE_LEN: {
        const len = Number(this.readVarintBigInt());
        this.pos += len;
        break;
      }
      case WIRE_FIXED32:
        this.pos += 4;
        break;
      default:
        throw new Error(`Unsupported protobuf wire type: ${wireType}`);
    }
  }
}

function encodeMessageOptions(opts: ProtoMessageOptionsPayload): Uint8Array {
  const w = new BinaryWriter();
  w.writeOptionalBool(1, opts.needHistory);
  w.writeOptionalBool(2, opts.needConversation);
  w.writeOptionalBool(3, opts.needUnreadCount);
  w.writeOptionalBool(4, opts.needOnlinePush);
  w.writeOptionalBool(5, opts.needOfflinePush);
  w.writeOptionalBool(6, opts.senderSync);
  w.writeOptionalBool(7, opts.notification);
  w.writeOptionalBool(8, opts.needLastMessage);
  return w.finish();
}

function decodeMessageOptions(bytes: Uint8Array): ProtoMessageOptionsPayload {
  const r = new BinaryReader(bytes);
  const out: ProtoMessageOptionsPayload = {};
  while (!r.eof()) {
    const { fieldNumber, wireType } = r.readTag();
    switch (fieldNumber) {
      case 1: out.needHistory = r.readBool(); break;
      case 2: out.needConversation = r.readBool(); break;
      case 3: out.needUnreadCount = r.readBool(); break;
      case 4: out.needOnlinePush = r.readBool(); break;
      case 5: out.needOfflinePush = r.readBool(); break;
      case 6: out.senderSync = r.readBool(); break;
      case 7: out.notification = r.readBool(); break;
      case 8: out.needLastMessage = r.readBool(); break;
      default: r.skipField(wireType); break;
    }
  }
  return out;
}

export function encodeProtoMessage(msg: ProtoMessagePayload): Uint8Array {
  const w = new BinaryWriter();
  w.writeString(1, msg.clientMsgId);
  w.writeString(2, msg.serverMsgId);
  w.writeString(3, msg.senderId);
  w.writeString(4, msg.receiverId);
  w.writeString(5, msg.groupId);
  w.writeBytes(6, msg.content);
  w.writeInt32(7, msg.contentType);
  w.writeInt32(8, msg.chatType);
  w.writeInt64(9, msg.sendTime);
  w.writeInt64(10, msg.createTime);
  w.writeInt32(11, msg.status);
  w.writeInt32(12, msg.platformCode);
  if (msg.attributes) {
    for (const [k, v] of Object.entries(msg.attributes)) {
      const entry = new BinaryWriter();
      entry.writeString(1, k);
      entry.writeString(2, v);
      w.writeMessage(13, entry.finish());
    }
  }
  w.writeString(14, msg.uniqueId);
  w.writeInt32(15, msg.source);
  if (msg.options) {
    w.writeMessage(16, encodeMessageOptions(msg.options));
  }
  w.writeInt64(17, msg.seq);
  return w.finish();
}

export function decodeProtoMessage(bytes: Uint8Array): ProtoMessagePayload {
  const r = new BinaryReader(bytes);
  const out: ProtoMessagePayload = {};
  while (!r.eof()) {
    const { fieldNumber, wireType } = r.readTag();
    switch (fieldNumber) {
      case 1: out.clientMsgId = r.readString(); break;
      case 2: out.serverMsgId = r.readString(); break;
      case 3: out.senderId = r.readString(); break;
      case 4: out.receiverId = r.readString(); break;
      case 5: out.groupId = r.readString(); break;
      case 6: out.content = r.readBytes(); break;
      case 7: out.contentType = r.readInt32(); break;
      case 8: out.chatType = r.readInt32(); break;
      case 9: out.sendTime = r.readInt64(); break;
      case 10: out.createTime = r.readInt64(); break;
      case 11: out.status = r.readInt32(); break;
      case 12: out.platformCode = r.readInt32(); break;
      case 13: {
        const entryReader = new BinaryReader(r.readBytes());
        let key = "";
        let val = "";
        while (!entryReader.eof()) {
          const entryTag = entryReader.readTag();
          if (entryTag.fieldNumber === 1) key = entryReader.readString();
          else if (entryTag.fieldNumber === 2) val = entryReader.readString();
          else entryReader.skipField(entryTag.wireType);
        }
        if (!out.attributes) out.attributes = {};
        out.attributes[key] = val;
        break;
      }
      case 14: out.uniqueId = r.readString(); break;
      case 15: out.source = r.readInt32(); break;
      case 16: out.options = decodeMessageOptions(r.readBytes()); break;
      case 17: out.seq = r.readInt64(); break;
      default: r.skipField(wireType); break;
    }
  }
  return out;
}

export function encodeClientEnvelope(env: ProtoClientEnvelope): Uint8Array {
  const w = new BinaryWriter();
  w.writeInt32(1, env.command);
  w.writeString(2, env.requestId);

  if (env.auth) {
    const sub = new BinaryWriter();
    sub.writeString(1, env.auth.token);
    w.writeMessage(10, sub.finish());
  } else if (env.chatMessage) {
    w.writeMessage(11, encodeProtoMessage(env.chatMessage));
  } else if (env.chatRead) {
    const sub = new BinaryWriter();
    sub.writeString(1, env.chatRead.conversationId);
    sub.writeInt64(2, env.chatRead.readSeq);
    sub.writeString(3, env.chatRead.deviceId);
    sub.writeString(4, env.chatRead.opId);
    w.writeMessage(12, sub.finish());
  } else if (env.chatRevoke) {
    const sub = new BinaryWriter();
    sub.writeString(1, env.chatRevoke.conversationId);
    sub.writeString(2, env.chatRevoke.serverMsgId);
    sub.writeString(3, env.chatRevoke.opId);
    sub.writeString(4, env.chatRevoke.reason);
    w.writeMessage(13, sub.finish());
  } else if (env.chatTyping) {
    const sub = new BinaryWriter();
    sub.writeString(1, env.chatTyping.conversationId);
    sub.writeInt32(2, env.chatTyping.action);
    sub.writeInt32(3, env.chatTyping.ttlSeconds);
    w.writeMessage(14, sub.finish());
  } else if (env.chatDeliveryAck) {
    const sub = new BinaryWriter();
    sub.writeString(1, env.chatDeliveryAck.conversationId);
    sub.writeInt64(2, env.chatDeliveryAck.maxDeliveredSeq);
    sub.writeString(3, env.chatDeliveryAck.deviceId);
    sub.writeString(4, env.chatDeliveryAck.opId);
    w.writeMessage(15, sub.finish());
  }

  return w.finish();
}

export function decodeServerEnvelope(bytes: Uint8Array): ProtoServerEnvelope {
  const r = new BinaryReader(bytes);
  const out: ProtoServerEnvelope = { command: 0, requestId: "" };

  while (!r.eof()) {
    const { fieldNumber, wireType } = r.readTag();
    switch (fieldNumber) {
      case 1:
        out.command = r.readInt32();
        break;
      case 2:
        out.requestId = r.readString();
        break;
      case 9: {
        const sub = new BinaryReader(r.readBytes());
        const item: ProtoConnectResponsePayload = { connId: "", message: "" };
        while (!sub.eof()) {
          const t = sub.readTag();
          if (t.fieldNumber === 1) item.connId = sub.readString();
          else if (t.fieldNumber === 2) item.message = sub.readString();
          else sub.skipField(t.wireType);
        }
        out.connect = item;
        break;
      }
      case 10: {
        const sub = new BinaryReader(r.readBytes());
        const item: ProtoAuthResponsePayload = { userId: "", message: "" };
        while (!sub.eof()) {
          const t = sub.readTag();
          if (t.fieldNumber === 1) item.userId = sub.readString();
          else if (t.fieldNumber === 2) item.message = sub.readString();
          else sub.skipField(t.wireType);
        }
        out.auth = item;
        break;
      }
      case 11: {
        const sub = new BinaryReader(r.readBytes());
        const item: ProtoHeartbeatResponsePayload = { message: "" };
        while (!sub.eof()) {
          const t = sub.readTag();
          if (t.fieldNumber === 1) item.message = sub.readString();
          else sub.skipField(t.wireType);
        }
        out.heartbeat = item;
        break;
      }
      case 12: {
        const sub = new BinaryReader(r.readBytes());
        const item: ProtoChatSendAckPayload = {
          serverMsgId: "",
          clientMsgId: "",
          sendTime: 0,
          acceptedAt: 0,
          acceptedState: 0,
        };
        while (!sub.eof()) {
          const t = sub.readTag();
          if (t.fieldNumber === 1) item.serverMsgId = sub.readString();
          else if (t.fieldNumber === 2) item.clientMsgId = sub.readString();
          else if (t.fieldNumber === 3) item.sendTime = sub.readInt64();
          else if (t.fieldNumber === 4) item.acceptedAt = sub.readInt64();
          else if (t.fieldNumber === 5) item.acceptedState = sub.readInt32();
          else sub.skipField(t.wireType);
        }
        out.chatSendAck = item;
        break;
      }
      case 13:
        out.chatMessage = decodeProtoMessage(r.readBytes());
        break;
      case 14: {
        const sub = new BinaryReader(r.readBytes());
        const item: ProtoErrorResponsePayload = { code: 0, message: "" };
        while (!sub.eof()) {
          const t = sub.readTag();
          if (t.fieldNumber === 1) item.code = sub.readInt32();
          else if (t.fieldNumber === 2) item.message = sub.readString();
          else sub.skipField(t.wireType);
        }
        out.error = item;
        break;
      }
      case 15: {
        const sub = new BinaryReader(r.readBytes());
        const item: ProtoChatReadNotifyPayload = {
          conversationId: "",
          readerId: "",
          readSeq: 0,
          updatedAt: 0,
        };
        while (!sub.eof()) {
          const t = sub.readTag();
          if (t.fieldNumber === 1) item.conversationId = sub.readString();
          else if (t.fieldNumber === 2) item.readerId = sub.readString();
          else if (t.fieldNumber === 3) item.readSeq = sub.readInt64();
          else if (t.fieldNumber === 4) item.updatedAt = sub.readInt64();
          else sub.skipField(t.wireType);
        }
        out.chatReadNotify = item;
        break;
      }
      case 16: {
        const sub = new BinaryReader(r.readBytes());
        const item: ProtoChatRevokeNotifyPayload = {
          conversationId: "",
          serverMsgId: "",
          operatorUserId: "",
          operatorName: "",
          targetSenderId: "",
          targetSenderName: "",
          revokedAt: 0,
          mutationVersion: 0,
        };
        while (!sub.eof()) {
          const t = sub.readTag();
          if (t.fieldNumber === 1) item.conversationId = sub.readString();
          else if (t.fieldNumber === 2) item.serverMsgId = sub.readString();
          else if (t.fieldNumber === 3) item.operatorUserId = sub.readString();
          else if (t.fieldNumber === 4) item.operatorName = sub.readString();
          else if (t.fieldNumber === 5) item.targetSenderId = sub.readString();
          else if (t.fieldNumber === 6) item.targetSenderName = sub.readString();
          else if (t.fieldNumber === 7) item.revokedAt = sub.readInt64();
          else if (t.fieldNumber === 8) item.mutationVersion = sub.readInt64();
          else sub.skipField(t.wireType);
        }
        out.chatRevokeNotify = item;
        break;
      }
      case 17: {
        const sub = new BinaryReader(r.readBytes());
        const item: ProtoForceLogoutNotifyPayload = {
          reason: "",
          sessionId: "",
          deviceId: "",
          occurredAt: 0,
        };
        while (!sub.eof()) {
          const t = sub.readTag();
          if (t.fieldNumber === 1) item.reason = sub.readString();
          else if (t.fieldNumber === 2) item.sessionId = sub.readString();
          else if (t.fieldNumber === 3) item.deviceId = sub.readString();
          else if (t.fieldNumber === 4) item.occurredAt = sub.readInt64();
          else sub.skipField(t.wireType);
        }
        out.forceLogout = item;
        break;
      }
      case 18: {
        const sub = new BinaryReader(r.readBytes());
        const item: ProtoChatTypingNotifyPayload = {
          conversationId: "",
          senderId: "",
          action: 0,
          expiresAt: 0,
        };
        while (!sub.eof()) {
          const t = sub.readTag();
          if (t.fieldNumber === 1) item.conversationId = sub.readString();
          else if (t.fieldNumber === 2) item.senderId = sub.readString();
          else if (t.fieldNumber === 3) item.action = sub.readInt32();
          else if (t.fieldNumber === 4) item.expiresAt = sub.readInt64();
          else sub.skipField(t.wireType);
        }
        out.chatTypingNotify = item;
        break;
      }
      case 19: {
        const sub = new BinaryReader(r.readBytes());
        const item: ProtoChatDeliveryNotifyPayload = {
          conversationId: "",
          recipientId: "",
          deviceId: "",
          deliveredSeq: 0,
          updatedAt: 0,
        };
        while (!sub.eof()) {
          const t = sub.readTag();
          if (t.fieldNumber === 1) item.conversationId = sub.readString();
          else if (t.fieldNumber === 2) item.recipientId = sub.readString();
          else if (t.fieldNumber === 3) item.deviceId = sub.readString();
          else if (t.fieldNumber === 4) item.deliveredSeq = sub.readInt64();
          else if (t.fieldNumber === 5) item.updatedAt = sub.readInt64();
          else sub.skipField(t.wireType);
        }
        out.chatDeliveryNotify = item;
        break;
      }
      case 20: {
        const sub = new BinaryReader(r.readBytes());
        const item: ProtoServerGoawayNotifyPayload = {
          reason: 0,
          reconnectDelayMinMs: 0,
          reconnectDelayMaxMs: 0,
          deadlineInMs: 0,
          endpointHints: [],
        };
        while (!sub.eof()) {
          const t = sub.readTag();
          if (t.fieldNumber === 1) item.reason = sub.readInt32();
          else if (t.fieldNumber === 2) item.reconnectDelayMinMs = sub.readInt32();
          else if (t.fieldNumber === 3) item.reconnectDelayMaxMs = sub.readInt32();
          else if (t.fieldNumber === 4) item.deadlineInMs = sub.readInt64();
          else if (t.fieldNumber === 5) item.endpointHints.push(sub.readString());
          else sub.skipField(t.wireType);
        }
        out.serverGoaway = item;
        break;
      }
      default:
        r.skipField(wireType);
        break;
    }
  }

  return out;
}

/**
 * 测试辅助：编码 ProtoServerEnvelope，供单测验证服务端下行帧解码。
 */
export function encodeServerEnvelopeForTest(env: ProtoServerEnvelope): Uint8Array {
  const w = new BinaryWriter();
  w.writeInt32(1, env.command);
  w.writeString(2, env.requestId);

  if (env.connect) {
    const sub = new BinaryWriter();
    sub.writeString(1, env.connect.connId);
    sub.writeString(2, env.connect.message);
    w.writeMessage(9, sub.finish());
  } else if (env.auth) {
    const sub = new BinaryWriter();
    sub.writeString(1, env.auth.userId);
    sub.writeString(2, env.auth.message);
    w.writeMessage(10, sub.finish());
  } else if (env.heartbeat) {
    const sub = new BinaryWriter();
    sub.writeString(1, env.heartbeat.message);
    w.writeMessage(11, sub.finish());
  } else if (env.chatSendAck) {
    const sub = new BinaryWriter();
    sub.writeString(1, env.chatSendAck.serverMsgId);
    sub.writeString(2, env.chatSendAck.clientMsgId);
    sub.writeInt64(3, env.chatSendAck.sendTime);
    sub.writeInt64(4, env.chatSendAck.acceptedAt);
    sub.writeInt32(5, env.chatSendAck.acceptedState);
    w.writeMessage(12, sub.finish());
  } else if (env.chatMessage) {
    w.writeMessage(13, encodeProtoMessage(env.chatMessage));
  } else if (env.error) {
    const sub = new BinaryWriter();
    sub.writeInt32(1, env.error.code);
    sub.writeString(2, env.error.message);
    w.writeMessage(14, sub.finish());
  } else if (env.chatReadNotify) {
    const sub = new BinaryWriter();
    sub.writeString(1, env.chatReadNotify.conversationId);
    sub.writeString(2, env.chatReadNotify.readerId);
    sub.writeInt64(3, env.chatReadNotify.readSeq);
    sub.writeInt64(4, env.chatReadNotify.updatedAt);
    w.writeMessage(15, sub.finish());
  } else if (env.chatRevokeNotify) {
    const sub = new BinaryWriter();
    sub.writeString(1, env.chatRevokeNotify.conversationId);
    sub.writeString(2, env.chatRevokeNotify.serverMsgId);
    sub.writeString(3, env.chatRevokeNotify.operatorUserId);
    sub.writeString(4, env.chatRevokeNotify.operatorName);
    sub.writeString(5, env.chatRevokeNotify.targetSenderId);
    sub.writeString(6, env.chatRevokeNotify.targetSenderName);
    sub.writeInt64(7, env.chatRevokeNotify.revokedAt);
    sub.writeInt64(8, env.chatRevokeNotify.mutationVersion);
    w.writeMessage(16, sub.finish());
  } else if (env.forceLogout) {
    const sub = new BinaryWriter();
    sub.writeString(1, env.forceLogout.reason);
    sub.writeString(2, env.forceLogout.sessionId);
    sub.writeString(3, env.forceLogout.deviceId);
    sub.writeInt64(4, env.forceLogout.occurredAt);
    w.writeMessage(17, sub.finish());
  } else if (env.chatTypingNotify) {
    const sub = new BinaryWriter();
    sub.writeString(1, env.chatTypingNotify.conversationId);
    sub.writeString(2, env.chatTypingNotify.senderId);
    sub.writeInt32(3, env.chatTypingNotify.action);
    sub.writeInt64(4, env.chatTypingNotify.expiresAt);
    w.writeMessage(18, sub.finish());
  } else if (env.chatDeliveryNotify) {
    const sub = new BinaryWriter();
    sub.writeString(1, env.chatDeliveryNotify.conversationId);
    sub.writeString(2, env.chatDeliveryNotify.recipientId);
    sub.writeString(3, env.chatDeliveryNotify.deviceId);
    sub.writeInt64(4, env.chatDeliveryNotify.deliveredSeq);
    sub.writeInt64(5, env.chatDeliveryNotify.updatedAt);
    w.writeMessage(19, sub.finish());
  } else if (env.serverGoaway) {
    const sub = new BinaryWriter();
    sub.writeInt32(1, env.serverGoaway.reason);
    sub.writeInt32(2, env.serverGoaway.reconnectDelayMinMs);
    sub.writeInt32(3, env.serverGoaway.reconnectDelayMaxMs);
    sub.writeInt64(4, env.serverGoaway.deadlineInMs);
    for (const hint of env.serverGoaway.endpointHints) {
      sub.writeString(5, hint);
    }
    w.writeMessage(20, sub.finish());
  }

  return w.finish();
}
