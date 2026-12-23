import {
  CommandType,
  type ConnectionStatus,
  ErrorAction,
  type ErrorActionName,
  getErrorAction,
  lookupErrorSpec,
  PlatformType,
  type TypingActionCode,
  type WebSocketLike,
  type WebSocketLikeConstructor,
} from "../types/im.js";
import { generateId } from "../utils/encoding.js";
import {
  decodeServerEnvelope,
  encodeClientEnvelope,
  type ProtoChatDeliveryNotifyPayload,
  type ProtoChatReadNotifyPayload,
  type ProtoChatRevokeNotifyPayload,
  type ProtoChatSendAckPayload,
  type ProtoChatTypingNotifyPayload,
  type ProtoErrorResponsePayload,
  type ProtoForceLogoutNotifyPayload,
  type ProtoMessagePayload,
  type ProtoServerGoawayNotifyPayload,
} from "./protoCodec.js";

export interface CheeseWsClientOptions {
  /** 可选自定义 WebSocket 构造器，用于在旧版 Node.js 中注入 ws 库或单测 mock。 */
  webSocket?: WebSocketLikeConstructor;
}

const WS_OPEN = 1;

export interface WsGatewayCallbacks {
  onStateChange?: (state: ConnectionStatus, attempts: number) => void;
  onAuthenticated?: (userId: string) => void;
  onChatMessage?: (msg: ProtoMessagePayload) => void;
  onChatSendAck?: (ack: ProtoChatSendAckPayload) => void;
  onChatReadNotify?: (notify: ProtoChatReadNotifyPayload) => void;
  onChatRevokeNotify?: (notify: ProtoChatRevokeNotifyPayload) => void;
  onChatTypingNotify?: (notify: ProtoChatTypingNotifyPayload) => void;
  onChatDeliveryNotify?: (notify: ProtoChatDeliveryNotifyPayload) => void;
  onForceLogout?: (notify: ProtoForceLogoutNotifyPayload) => void;
  onServerGoaway?: (notify: ProtoServerGoawayNotifyPayload) => void;
  onReauthenticate?: (err: WsCommandError) => void;
  onAuthRejected?: (err: WsCommandError) => void;
  onError?: (err: WsCommandError) => void;
  onLatency?: (latencyMs: number) => void;
}

export interface WsCommandErrorOptions {
  status?: number;
  errorName?: string;
  action?: ErrorActionName;
}

export class WsCommandError extends Error {
  readonly status?: number;
  readonly code: number;
  readonly errorName: string;
  readonly action: ErrorActionName;
  readonly requestId: string;

  constructor(
    code: number,
    message: string,
    requestId = "",
    options: WsCommandErrorOptions = {},
  ) {
    super(message || `Protocol error (${code})`);
    this.name = "WsCommandError";
    this.status = options.status;
    const normalizedCode = Number.isInteger(code) ? code : 0;
    this.code = normalizedCode;
    const spec = normalizedCode !== 0 ? lookupErrorSpec(normalizedCode) : undefined;
    this.errorName = options.errorName ?? spec?.name ?? "";
    this.action =
      options.action ??
      (normalizedCode !== 0 ? getErrorAction(normalizedCode) : ErrorAction.UNKNOWN);
    this.requestId = requestId;
  }
}

interface PendingSend {
  clientMsgId: string;
  requestId: string;
  resolve: (ack: ProtoChatSendAckPayload) => void;
  reject: (err: Error) => void;
  timer: ReturnType<typeof setTimeout>;
}

const HEARTBEAT_INTERVAL_MS = 25_000;
const SEND_ACK_TIMEOUT_MS = 10_000;
const RECONNECT_BASE_MS = 1_000;
const RECONNECT_CAP_MS = 30_000;

/**
 * CheeseIM WebSocket 二进制 Protobuf 网关客户端。
 * 负责连接鉴权、心跳测速、Full Jitter 指数退避重连及指令收发。
 */
export class CheeseWsClient {
  private ws: WebSocketLike | null = null;
  private wsUrl = "";
  private token = "";
  private deviceId = "";
  private state: ConnectionStatus = "disconnected";
  private manualClose = false;
  private reconnectAttempts = 0;
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  private goawayTimer: ReturnType<typeof setTimeout> | null = null;
  private goawayMigrating = false;
  private heartbeatTimer: ReturnType<typeof setInterval> | null = null;
  private pendingHeartbeatSentAt: number | null = null;
  private pendingSends = new Map<string, PendingSend>();
  private pendingSendsByRequestId = new Map<string, PendingSend>();
  private readonly callbacks: WsGatewayCallbacks;
  private readonly webSocketCtor?: WebSocketLikeConstructor;

  constructor(callbacks: WsGatewayCallbacks = {}, options: CheeseWsClientOptions = {}) {
    this.callbacks = callbacks;
    this.webSocketCtor = options.webSocket;
  }

  getState(): ConnectionStatus {
    return this.state;
  }

  getReconnectAttempts(): number {
    return this.reconnectAttempts;
  }

  getResolvedWsUrl(): string {
    return this.wsUrl;
  }

  connect(wsUrl: string, token: string, deviceId: string): void {
    this.wsUrl = resolveWsUrl(wsUrl);
    this.token = token;
    this.deviceId = deviceId;
    this.manualClose = false;
    this.reconnectAttempts = 0;
    this.clearReconnectTimer();
    this.clearGoawayTimer();
    this.openSocket();
  }

  reconnectNow(): void {
    if (!this.token || !this.wsUrl) return;
    this.manualClose = false;
    this.reconnectAttempts = 0;
    this.clearReconnectTimer();
    this.clearGoawayTimer();
    this.closeSocketInternal();
    this.openSocket();
  }

  disconnect(): void {
    this.manualClose = true;
    this.clearReconnectTimer();
    this.clearGoawayTimer();
    this.stopHeartbeat();
    this.rejectAllPending(new Error("WebSocket 连接已主动关闭"));
    this.closeSocketInternal();
    this.setState("disconnected");
  }

  sendChatMessage(msg: ProtoMessagePayload): Promise<ProtoChatSendAckPayload> {
    if (this.state !== "connected" || !this.ws || this.ws.readyState !== WS_OPEN) {
      return Promise.reject(new Error("网关未连接，无法发送消息"));
    }
    const clientMsgId = msg.clientMsgId || generateId("cmsg");
    const requestId = generateId("send");
    const frame = encodeClientEnvelope({
      command: CommandType.CHAT_SEND,
      requestId,
      chatMessage: {
        ...msg,
        clientMsgId,
        platformCode: msg.platformCode ?? PlatformType.WEB,
      },
    });

    return new Promise<ProtoChatSendAckPayload>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pendingSends.delete(clientMsgId);
        this.pendingSendsByRequestId.delete(requestId);
        reject(new Error("发送消息等待服务端 ACK 超时"));
      }, SEND_ACK_TIMEOUT_MS);

      const pending: PendingSend = { clientMsgId, requestId, resolve, reject, timer };
      this.pendingSends.set(clientMsgId, pending);
      this.pendingSendsByRequestId.set(requestId, pending);
      try {
        this.ws!.send(frame);
      } catch (err) {
        clearTimeout(timer);
        this.pendingSends.delete(clientMsgId);
        this.pendingSendsByRequestId.delete(requestId);
        reject(err instanceof Error ? err : new Error("WebSocket 发送失败"));
      }
    });
  }

  sendDeliveryAck(conversationId: string, maxDeliveredSeq: number): void {
    if (this.state !== "connected" || !this.ws || this.ws.readyState !== WS_OPEN) return;
    if (maxDeliveredSeq <= 0) return;
    const frame = encodeClientEnvelope({
      command: CommandType.CHAT_DELIVERY,
      requestId: generateId("dlv"),
      chatDeliveryAck: {
        conversationId,
        maxDeliveredSeq,
        deviceId: this.deviceId,
        opId: generateId("op"),
      },
    });
    this.ws.send(frame);
  }

  sendReadWatermark(conversationId: string, readSeq: number): void {
    if (this.state !== "connected" || !this.ws || this.ws.readyState !== WS_OPEN) return;
    if (readSeq <= 0) return;
    const frame = encodeClientEnvelope({
      command: CommandType.CHAT_READ,
      requestId: generateId("read"),
      chatRead: {
        conversationId,
        readSeq,
        deviceId: this.deviceId,
        opId: generateId("op"),
      },
    });
    this.ws.send(frame);
  }

  sendRevoke(conversationId: string, serverMsgId: string, reason = ""): void {
    if (this.state !== "connected" || !this.ws || this.ws.readyState !== WS_OPEN) return;
    const frame = encodeClientEnvelope({
      command: CommandType.CHAT_REVOKE,
      requestId: generateId("rev"),
      chatRevoke: {
        conversationId,
        serverMsgId,
        opId: generateId("op"),
        reason,
      },
    });
    this.ws.send(frame);
  }

  sendTyping(conversationId: string, action: TypingActionCode, ttlSeconds = 5): void {
    if (this.state !== "connected" || !this.ws || this.ws.readyState !== WS_OPEN) return;
    const frame = encodeClientEnvelope({
      command: CommandType.CHAT_TYPING,
      requestId: generateId("typ"),
      chatTyping: {
        conversationId,
        action,
        ttlSeconds,
      },
    });
    this.ws.send(frame);
  }

  private openSocket(): void {
    this.closeSocketInternal();
    this.setState(this.reconnectAttempts > 0 ? "reconnecting" : "connecting");

    const WsCtor =
      this.webSocketCtor ??
      (globalThis.WebSocket as unknown as WebSocketLikeConstructor | undefined);
    if (!WsCtor) {
      throw new Error(
        "当前运行时未提供全局 WebSocket，请升级至 Node.js 22+ 或通过 options.webSocket 注入（如 ws 库）",
      );
    }

    const ws = new WsCtor(this.wsUrl);
    ws.binaryType = "arraybuffer";
    this.ws = ws;

    ws.onopen = () => {
      if (this.ws !== ws) return;
      this.setState("authenticating");
      const authFrame = encodeClientEnvelope({
        command: CommandType.AUTH,
        requestId: generateId("auth"),
        auth: { token: this.token },
      });
      ws.send(authFrame);
    };

    ws.onmessage = (event: { data: unknown }) => {
      if (this.ws !== ws) return;
      const data = event.data;
      if (data instanceof ArrayBuffer) {
        this.handleBinaryFrame(new Uint8Array(data));
      } else if (ArrayBuffer.isView(data)) {
        this.handleBinaryFrame(new Uint8Array(data.buffer, data.byteOffset, data.byteLength));
      } else if (typeof Blob !== "undefined" && data instanceof Blob) {
        void data.arrayBuffer().then((buf) => {
          if (this.ws === ws) this.handleBinaryFrame(new Uint8Array(buf));
        });
      }
    };

    ws.onerror = () => {
      // onclose 会紧随触发重连调度
    };

    ws.onclose = () => {
      if (this.ws !== ws) return;
      this.stopHeartbeat();
      this.rejectAllPending(new Error("WebSocket 连接已断开"));
      if (this.manualClose) {
        this.setState("disconnected");
        return;
      }
      this.scheduleReconnect();
    };
  }

  private handleBinaryFrame(bytes: Uint8Array): void {
    let envelope;
    try {
      envelope = decodeServerEnvelope(bytes);
    } catch {
      this.callbacks.onError?.(
        new WsCommandError(0, "Malformed protocol frame", "", {
          action: ErrorAction.UNKNOWN,
        }),
      );
      return;
    }

    switch (envelope.command) {
      case CommandType.AUTH:
        if (envelope.auth) {
          this.reconnectAttempts = 0;
          this.clearGoawayTimer();
          this.setState("connected");
          this.startHeartbeat();
          this.callbacks.onAuthenticated?.(envelope.auth.userId);
        }
        break;

      case CommandType.HEARTBEAT:
        if (this.pendingHeartbeatSentAt !== null) {
          const rtt = Math.max(1, Date.now() - this.pendingHeartbeatSentAt);
          this.pendingHeartbeatSentAt = null;
          this.callbacks.onLatency?.(rtt);
        }
        break;

      case CommandType.CHAT_SEND_ACK:
        if (envelope.chatSendAck) {
          const pending = this.pendingSends.get(envelope.chatSendAck.clientMsgId);
          if (pending) {
            clearTimeout(pending.timer);
            this.pendingSends.delete(pending.clientMsgId);
            this.pendingSendsByRequestId.delete(pending.requestId);
            pending.resolve(envelope.chatSendAck);
          }
          this.callbacks.onChatSendAck?.(envelope.chatSendAck);
        }
        break;

      case CommandType.CHAT_RECV:
        if (envelope.chatMessage) {
          this.callbacks.onChatMessage?.(envelope.chatMessage);
        }
        break;

      case CommandType.CHAT_READ:
        if (envelope.chatReadNotify) {
          this.callbacks.onChatReadNotify?.(envelope.chatReadNotify);
        }
        break;

      case CommandType.CHAT_REVOKE:
        if (envelope.chatRevokeNotify) {
          this.callbacks.onChatRevokeNotify?.(envelope.chatRevokeNotify);
        }
        break;

      case CommandType.CHAT_TYPING:
        if (envelope.chatTypingNotify) {
          this.callbacks.onChatTypingNotify?.(envelope.chatTypingNotify);
        }
        break;

      case CommandType.CHAT_DELIVERY:
        if (envelope.chatDeliveryNotify) {
          this.callbacks.onChatDeliveryNotify?.(envelope.chatDeliveryNotify);
        }
        break;

      case CommandType.FORCE_LOGOUT:
        if (envelope.forceLogout) {
          this.manualClose = true;
          this.clearReconnectTimer();
          this.clearGoawayTimer();
          this.stopHeartbeat();
          this.closeSocketInternal();
          this.setState("disconnected");
          this.callbacks.onForceLogout?.(envelope.forceLogout);
        }
        break;

      case CommandType.SERVER_GOAWAY:
        if (envelope.serverGoaway) {
          this.handleServerGoaway(envelope.serverGoaway);
        }
        break;

      case CommandType.ERROR:
        this.handleCommandError(envelope.requestId, envelope.error);
        break;

      default:
        break;
    }
  }

  private handleCommandError(
    requestId: string,
    errorPayload?: ProtoErrorResponsePayload,
  ): void {
    if (!errorPayload || errorPayload.code === 0) {
      const protocolErr = new WsCommandError(0, "Invalid protocol error payload", requestId, {
        action: ErrorAction.UNKNOWN,
      });
      this.rejectPendingOrNotify(requestId, protocolErr);
      return;
    }

    const cmdError = new WsCommandError(errorPayload.code, errorPayload.message, requestId);

    if (this.state === "authenticating") {
      switch (cmdError.action) {
        case ErrorAction.REAUTHENTICATE:
          this.stopConnectionPermanently();
          this.callbacks.onReauthenticate?.(cmdError);
          this.callbacks.onError?.(cmdError);
          if (!this.callbacks.onReauthenticate) {
            this.callbacks.onForceLogout?.({
              reason: cmdError.message,
              sessionId: "",
              deviceId: this.deviceId,
              occurredAt: Date.now(),
            });
          }
          return;

        case ErrorAction.REJECT:
          this.stopConnectionPermanently();
          this.callbacks.onAuthRejected?.(cmdError);
          this.callbacks.onError?.(cmdError);
          return;

        case ErrorAction.RECONNECT:
        case ErrorAction.BACKOFF:
          this.stopHeartbeat();
          this.closeSocketInternal();
          this.callbacks.onError?.(cmdError);
          if (!this.manualClose) {
            this.scheduleReconnect();
          }
          return;

        default:
          this.stopConnectionPermanently();
          this.callbacks.onError?.(cmdError);
          return;
      }
    }

    this.rejectPendingOrNotify(requestId, cmdError);
  }

  private rejectPendingOrNotify(requestId: string, cmdError: WsCommandError): void {
    const pending = requestId ? this.pendingSendsByRequestId.get(requestId) : undefined;
    if (pending) {
      clearTimeout(pending.timer);
      this.pendingSends.delete(pending.clientMsgId);
      this.pendingSendsByRequestId.delete(pending.requestId);
      pending.reject(cmdError);
      return;
    }
    this.callbacks.onError?.(cmdError);
  }

  private stopConnectionPermanently(): void {
    this.manualClose = true;
    this.clearReconnectTimer();
    this.clearGoawayTimer();
    this.stopHeartbeat();
    this.closeSocketInternal();
    this.setState("disconnected");
  }

  private startHeartbeat(): void {
    this.stopHeartbeat();
    this.sendHeartbeat();
    this.heartbeatTimer = setInterval(() => {
      this.sendHeartbeat();
    }, HEARTBEAT_INTERVAL_MS);
  }

  private sendHeartbeat(): void {
    if (!this.ws || this.ws.readyState !== WS_OPEN) return;
    this.pendingHeartbeatSentAt = Date.now();
    const frame = encodeClientEnvelope({
      command: CommandType.HEARTBEAT,
      requestId: generateId("hb"),
    });
    this.ws.send(frame);
  }

  private stopHeartbeat(): void {
    if (this.heartbeatTimer) {
      clearInterval(this.heartbeatTimer);
      this.heartbeatTimer = null;
    }
    this.pendingHeartbeatSentAt = null;
  }

  private scheduleReconnect(): void {
    this.reconnectAttempts += 1;
    this.setState("reconnecting");
    const maxDelay = Math.min(RECONNECT_CAP_MS, RECONNECT_BASE_MS * Math.pow(2, this.reconnectAttempts - 1));
    // Full Jitter: [0, min(cap, base * 2^attempt)]，保底 250ms 避免紧循环
    const delayMs = Math.max(250, Math.floor(Math.random() * maxDelay));
    this.clearReconnectTimer();
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null;
      if (!this.manualClose) {
        this.openSocket();
      }
    }, delayMs);
  }

  private clearReconnectTimer(): void {
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
  }

  private clearGoawayTimer(): void {
    if (this.goawayTimer) {
      clearTimeout(this.goawayTimer);
      this.goawayTimer = null;
    }
    this.goawayMigrating = false;
  }

  /**
   * 处理服务端排空迁移通知：在 [reconnectDelayMinMs, min(reconnectDelayMaxMs, deadlineInMs - 2000)]
   * 内随机延迟后平滑切换连接，不触发 FORCE_LOGOUT 也不清空本地会话与 Token。
   */
  private handleServerGoaway(notify: ProtoServerGoawayNotifyPayload): void {
    this.callbacks.onServerGoaway?.(notify);
    if (this.goawayMigrating || this.manualClose) {
      return;
    }
    this.goawayMigrating = true;
    const minMs = Math.max(0, notify.reconnectDelayMinMs || 0);
    const rawMaxMs = Math.max(minMs, notify.reconnectDelayMaxMs || minMs);
    const deadlineCapMs = notify.deadlineInMs > 0 ? Math.max(0, notify.deadlineInMs - 2_000) : rawMaxMs;
    const effectiveMaxMs = Math.min(rawMaxMs, deadlineCapMs);
    const effectiveMinMs = Math.min(minMs, effectiveMaxMs);
    const span = Math.max(0, effectiveMaxMs - effectiveMinMs);
    const delayMs = effectiveMinMs + Math.floor(Math.random() * (span + 1));

    const wsHint = notify.endpointHints?.find((hint) => /^wss?:\/\//i.test(hint.trim()));
    if (wsHint) {
      this.wsUrl = resolveWsUrl(wsHint);
    }

    this.goawayTimer = setTimeout(() => {
      this.goawayTimer = null;
      this.goawayMigrating = false;
      if (this.manualClose || !this.token || !this.wsUrl) {
        return;
      }
      this.reconnectAttempts = 0;
      this.clearReconnectTimer();
      this.stopHeartbeat();
      this.closeSocketInternal();
      this.openSocket();
    }, delayMs);
  }

  private closeSocketInternal(): void {
    if (!this.ws) return;
    const prev = this.ws;
    this.ws = null;
    prev.onopen = null;
    prev.onmessage = null;
    prev.onerror = null;
    prev.onclose = null;
    try {
      prev.close();
    } catch {
      // 忽略关闭异常
    }
  }

  private rejectAllPending(err: Error): void {
    for (const [, pending] of this.pendingSends) {
      clearTimeout(pending.timer);
      pending.reject(err);
    }
    this.pendingSends.clear();
    this.pendingSendsByRequestId.clear();
  }

  private setState(next: ConnectionStatus): void {
    if (this.state === next) return;
    this.state = next;
    this.callbacks.onStateChange?.(next, this.reconnectAttempts);
  }
}

export function resolveWsUrl(configured: string): string {
  const trimmed = configured.trim();
  if (trimmed) {
    if (trimmed.startsWith("ws://") || trimmed.startsWith("wss://")) {
      return trimmed;
    }
    if (trimmed.startsWith("/")) {
      const proto = typeof window !== "undefined" && window.location.protocol === "https:" ? "wss:" : "ws:";
      const host = typeof window !== "undefined" ? window.location.host : "127.0.0.1:5173";
      return `${proto}//${host}${trimmed}`;
    }
    return trimmed;
  }
  const proto = typeof window !== "undefined" && window.location.protocol === "https:" ? "wss:" : "ws:";
  const host = typeof window !== "undefined" ? window.location.host : "127.0.0.1:5173";
  return `${proto}//${host}/ws`;
}
