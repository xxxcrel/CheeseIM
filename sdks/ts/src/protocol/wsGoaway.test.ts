import { describe, expect, it, vi } from "vitest";
import { CommandType, GoawayReason, type WebSocketLike } from "../types/im.js";
import { decodeServerEnvelope, encodeServerEnvelopeForTest } from "./protoCodec.js";
import { CheeseWsClient } from "./wsClient.js";

class FakeWebSocket implements WebSocketLike {
  static instances: FakeWebSocket[] = [];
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
    FakeWebSocket.instances.push(this);
  }

  send(data: Uint8Array): void {
    this.sent.push(data);
  }

  close(): void {
    this.closed = true;
    this.readyState = 3;
  }

  emitServerFrame(bytes: Uint8Array): void {
    this.onmessage?.({ data: bytes });
  }
}

describe("SERVER_GOAWAY(38)", () => {
  it("encodes and decodes ProtoServerGoawayNotify roundtrip", () => {
    const raw = encodeServerEnvelopeForTest({
      command: CommandType.SERVER_GOAWAY,
      requestId: "goaway-1",
      serverGoaway: {
        reason: GoawayReason.NODE_DRAINING,
        reconnectDelayMinMs: 1000,
        reconnectDelayMaxMs: 5000,
        deadlineInMs: 25000,
        endpointHints: ["wss://gw-2.internal/ws"],
      },
    });
    const decoded = decodeServerEnvelope(raw);
    expect(decoded.command).toBe(CommandType.SERVER_GOAWAY);
    expect(decoded.requestId).toBe("goaway-1");
    expect(decoded.serverGoaway).toEqual({
      reason: GoawayReason.NODE_DRAINING,
      reconnectDelayMinMs: 1000,
      reconnectDelayMaxMs: 5000,
      deadlineInMs: 25000,
      endpointHints: ["wss://gw-2.internal/ws"],
    });
  });

  it("migrates cleanly without forceLogout and deduplicates repeated goaway frames", () => {
    vi.useFakeTimers();
    FakeWebSocket.instances = [];
    const onForceLogout = vi.fn();
    const onServerGoaway = vi.fn();
    const client = new CheeseWsClient(
      { onForceLogout, onServerGoaway },
      { webSocket: FakeWebSocket },
    );

    client.connect("ws://gw-1.local/ws", "tok-abc", "dev-1");
    expect(FakeWebSocket.instances).toHaveLength(1);
    const first = FakeWebSocket.instances[0];
    first.onopen?.();
    first.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.AUTH,
        requestId: "auth-1",
        auth: { userId: "u1", message: "ok" },
      }),
    );
    expect(client.getState()).toBe("connected");

    const goawayBytes = encodeServerEnvelopeForTest({
      command: CommandType.SERVER_GOAWAY,
      requestId: "goaway-1",
      serverGoaway: {
        reason: GoawayReason.NODE_DRAINING,
        reconnectDelayMinMs: 50,
        reconnectDelayMaxMs: 50,
        deadlineInMs: 10000,
        endpointHints: ["ws://gw-2.local/ws"],
      },
    });
    first.emitServerFrame(goawayBytes);
    // 迁移中重复收到 GOAWAY 应幂等忽略，不触发二次建连
    first.emitServerFrame(goawayBytes);

    expect(onServerGoaway).toHaveBeenCalledTimes(2);
    expect(onForceLogout).not.toHaveBeenCalled();
    expect(FakeWebSocket.instances).toHaveLength(1);

    vi.advanceTimersByTime(60);
    expect(first.closed).toBe(true);
    expect(FakeWebSocket.instances).toHaveLength(2);
    expect(FakeWebSocket.instances[1].url).toBe("ws://gw-2.local/ws");
    expect(client.getReconnectAttempts()).toBe(0);
    expect(onForceLogout).not.toHaveBeenCalled();

    client.disconnect();
    vi.useRealTimers();
  });
});
