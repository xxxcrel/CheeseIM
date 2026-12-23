import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it, vi } from "vitest";
import {
  CommandType,
  ERROR_CATALOG,
  ErrorAction,
  ErrorCode,
  getErrorAction,
  getErrorName,
  lookupErrorSpec,
  type WebSocketLike,
} from "../types/im.js";
import { CheeseHttpClient, HttpApiError } from "./httpClient.js";
import { decodeServerEnvelope, encodeServerEnvelopeForTest } from "./protoCodec.js";
import { CheeseWsClient, WsCommandError } from "./wsClient.js";

const testDir = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(testDir, "..", "..", "..", "..");
const fixturesDir = path.join(repoRoot, "contracts", "errors", "fixtures");
const catalogPath = path.join(repoRoot, "contracts", "errors", "error-codes.json");

interface WireErrorSample {
  name: string;
  code: number;
  errorName: string;
  action: string;
  requestId: string;
  message: string;
  wsFile: string | null;
  wsBase64: string;
}

interface HttpErrorSample {
  name: string;
  httpStatus: number;
  headers: Record<string, string>;
  bodyJson: string;
  expectedCode: number;
  expectedName: string;
  expectedAction: string;
}

class MockWebSocket implements WebSocketLike {
  static instances: MockWebSocket[] = [];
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
    MockWebSocket.instances.push(this);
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

describe("Cross-language error catalog & fixtures (T7)", () => {
  it("matches contracts/errors/error-codes.json exactly", () => {
    const contract = JSON.parse(fs.readFileSync(catalogPath, "utf8")) as Array<{
      code: number;
      name: string;
      action: string;
    }>;
    expect(ERROR_CATALOG).toEqual(contract);
    for (const item of contract) {
      expect(lookupErrorSpec(item.code)).toEqual(item);
      expect(getErrorAction(item.code)).toBe(item.action);
      expect(getErrorName(item.code)).toBe(item.name);
    }
    expect(lookupErrorSpec(9999)).toBeUndefined();
    expect(getErrorAction(9999)).toBe(ErrorAction.UNKNOWN);
    expect(getErrorName(9999)).toBe("");
  });

  it("decodes all ws-error-envelope fixtures and rejects matching pending sends cleanly", async () => {
    const samples = JSON.parse(
      fs.readFileSync(path.join(fixturesDir, "wire-error-samples.json"), "utf8"),
    ) as WireErrorSample[];

    for (const sample of samples) {
      const bytes = Uint8Array.from(Buffer.from(sample.wsBase64, "base64"));
      if (sample.wsFile) {
        const fileBytes = new Uint8Array(fs.readFileSync(path.join(fixturesDir, sample.wsFile)));
        expect(bytes).toEqual(fileBytes);
      }

      const decoded = decodeServerEnvelope(bytes);
      expect(decoded.command).toBe(CommandType.ERROR);
      expect(decoded.requestId).toBe(sample.requestId);
      expect(decoded.error?.code).toBe(sample.code);
      expect(decoded.error?.message).toBe(sample.message);

      MockWebSocket.instances = [];
      const onForceLogout = vi.fn();
      const onError = vi.fn();
      const client = new CheeseWsClient(
        { onForceLogout, onError },
        { webSocket: MockWebSocket },
      );
      client.connect("ws://gw.local/ws", "tok-1", "dev-1");
      const ws = MockWebSocket.instances[0];
      ws.onopen?.();
      ws.emitServerFrame(
        encodeServerEnvelopeForTest({
          command: CommandType.AUTH,
          requestId: "auth-1",
          auth: { userId: "u1", message: "ok" },
        }),
      );

      if (sample.requestId) {
        // 发送两条消息，验证错误仅结束匹配 requestId 的 pending，另一条保持未决并正常 ACK
        const send1 = client.sendChatMessage({ clientMsgId: "c-target" });
        const sentEnvelope1 = decodeSentClientEnvelope(ws.sent[ws.sent.length - 1]);
        const send2 = client.sendChatMessage({ clientMsgId: "c-other" });
        const sentEnvelope2 = decodeSentClientEnvelope(ws.sent[ws.sent.length - 1]);

        const patchedBytes = encodeServerEnvelopeForTest({
          command: CommandType.ERROR,
          requestId: sentEnvelope1.requestId,
          error: decoded.error,
        });
        ws.emitServerFrame(patchedBytes);

        await expect(send1).rejects.toMatchObject({
          name: "WsCommandError",
          code: sample.code,
          errorName: sample.errorName,
          action: sample.action,
          requestId: sentEnvelope1.requestId,
        });
        expect(onForceLogout).not.toHaveBeenCalled();

        ws.emitServerFrame(
          encodeServerEnvelopeForTest({
            command: CommandType.CHAT_SEND_ACK,
            requestId: sentEnvelope2.requestId,
            chatSendAck: {
              serverMsgId: "srv-other",
              clientMsgId: "c-other",
              sendTime: 100,
              acceptedAt: 101,
              acceptedState: 1,
            },
          }),
        );
        await expect(send2).resolves.toMatchObject({ serverMsgId: "srv-other" });
      } else {
        ws.emitServerFrame(bytes);
        expect(onError).toHaveBeenCalledTimes(1);
        const errArg = onError.mock.calls[0][0] as WsCommandError;
        expect(errArg).toBeInstanceOf(WsCommandError);
        expect(errArg.code).toBe(sample.code);
        expect(errArg.errorName).toBe(sample.errorName);
        expect(errArg.action).toBe(sample.action);
        expect(errArg.requestId).toBe("");
        expect(onForceLogout).not.toHaveBeenCalled();
      }

      client.disconnect();
    }
  });

  it("drives authenticating stage strictly by ErrorAction without text matching or wrong forceLogout", () => {
    vi.useFakeTimers();

    const checkAuthCase = (
      code: number,
      message: string,
      expectation: {
        state: string;
        forceLogoutCalls: number;
        reauthCalls: number;
        rejectedCalls: number;
        reconnectScheduled: boolean;
      },
    ) => {
      MockWebSocket.instances = [];
      const onForceLogout = vi.fn();
      const onReauthenticate = vi.fn();
      const onAuthRejected = vi.fn();
      const onError = vi.fn();
      const client = new CheeseWsClient(
        { onForceLogout, onReauthenticate, onAuthRejected, onError },
        { webSocket: MockWebSocket },
      );

      client.connect("ws://gw.local/ws", "tok-1", "dev-1");
      const ws = MockWebSocket.instances[0];
      ws.onopen?.();
      expect(client.getState()).toBe("authenticating");

      ws.emitServerFrame(
        encodeServerEnvelopeForTest({
          command: CommandType.ERROR,
          requestId: "auth-req",
          error: { code, message },
        }),
      );

      expect(client.getState()).toBe(expectation.state);
      expect(onForceLogout).toHaveBeenCalledTimes(expectation.forceLogoutCalls);
      expect(onReauthenticate).toHaveBeenCalledTimes(expectation.reauthCalls);
      expect(onAuthRejected).toHaveBeenCalledTimes(expectation.rejectedCalls);
      expect(onError).toHaveBeenCalledTimes(1);

      if (expectation.reconnectScheduled) {
        vi.advanceTimersByTime(35_000);
        expect(MockWebSocket.instances.length).toBe(2);
      } else {
        vi.advanceTimersByTime(35_000);
        expect(MockWebSocket.instances.length).toBe(1);
      }
      client.disconnect();
    };

    // 1006 限流与 1703 排空即使文案包含 token/认证失败/鉴权 也不得触发 onForceLogout，应按退避/重连调度
    checkAuthCase(ErrorCode.RATE_LIMITED, "token 认证失败 鉴权", {
      state: "reconnecting",
      forceLogoutCalls: 0,
      reauthCalls: 0,
      rejectedCalls: 0,
      reconnectScheduled: true,
    });
    checkAuthCase(ErrorCode.NODE_DRAINING, "token invalid", {
      state: "reconnecting",
      forceLogoutCalls: 0,
      reauthCalls: 0,
      rejectedCalls: 0,
      reconnectScheduled: true,
    });

    // 1005 与未知码 9999 不得触发 onForceLogout，也不循环重连
    checkAuthCase(ErrorCode.INTERNAL_ERROR, "认证失败", {
      state: "disconnected",
      forceLogoutCalls: 0,
      reauthCalls: 0,
      rejectedCalls: 0,
      reconnectScheduled: false,
    });
    checkAuthCase(9999, "unknown error token", {
      state: "disconnected",
      forceLogoutCalls: 0,
      reauthCalls: 0,
      rejectedCalls: 0,
      reconnectScheduled: false,
    });

    // 1009 / 1010 属于明确拒绝 REJECT：停止重试并走 onAuthRejected
    checkAuthCase(ErrorCode.AUTHENTICATION_FAILED, "", {
      state: "disconnected",
      forceLogoutCalls: 0,
      reauthCalls: 0,
      rejectedCalls: 1,
      reconnectScheduled: false,
    });

    // 1003 属于 REAUTHENTICATE：通知 onReauthenticate，未传 onReauthenticate 时才回退 onForceLogout
    checkAuthCase(ErrorCode.TOKEN_INVALID, "", {
      state: "disconnected",
      forceLogoutCalls: 0,
      reauthCalls: 1,
      rejectedCalls: 0,
      reconnectScheduled: false,
    });

    MockWebSocket.instances = [];
    const fallbackLogout = vi.fn();
    const fallbackClient = new CheeseWsClient(
      { onForceLogout: fallbackLogout },
      { webSocket: MockWebSocket },
    );
    fallbackClient.connect("ws://gw.local/ws", "tok-1", "dev-1");
    MockWebSocket.instances[0].onopen?.();
    MockWebSocket.instances[0].emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.ERROR,
        requestId: "auth-req-fallback",
        error: { code: ErrorCode.TOKEN_INVALID, message: "" },
      }),
    );
    expect(fallbackLogout).toHaveBeenCalledTimes(1);
    fallbackClient.disconnect();

    vi.useRealTimers();
  });

  it("handles corrupted/empty WS error frames and unknown codes safely", async () => {
    MockWebSocket.instances = [];
    const onError = vi.fn();
    const onForceLogout = vi.fn();
    const client = new CheeseWsClient({ onError, onForceLogout }, { webSocket: MockWebSocket });
    client.connect("ws://gw.local/ws", "tok-1", "dev-1");
    const ws = MockWebSocket.instances[0];
    ws.onopen?.();
    ws.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.AUTH,
        requestId: "auth-1",
        auth: { userId: "u1", message: "ok" },
      }),
    );

    // 截断/损坏帧不得把原始字节放入错误文案
    ws.emitServerFrame(new Uint8Array([0x08, 0x5a, 0x72, 0x10, 0x08]));
    expect(onError).toHaveBeenCalledTimes(1);
    expect(onError.mock.calls[0][0].action).toBe(ErrorAction.UNKNOWN);
    expect(onForceLogout).not.toHaveBeenCalled();

    // 空错误体 (code=0)
    const pending = client.sendChatMessage({ clientMsgId: "c-empty" });
    const reqId = decodeSentClientEnvelope(ws.sent[ws.sent.length - 1]).requestId;
    ws.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.ERROR,
        requestId: reqId,
        error: { code: 0, message: "" },
      }),
    );
    await expect(pending).rejects.toMatchObject({
      code: 0,
      action: ErrorAction.UNKNOWN,
      requestId: reqId,
    });

    // 未知数字码 9876 保留原值且 action=UNKNOWN
    const pendingUnknown = client.sendChatMessage({ clientMsgId: "c-9876" });
    const reqIdUnknown = decodeSentClientEnvelope(ws.sent[ws.sent.length - 1]).requestId;
    ws.emitServerFrame(
      encodeServerEnvelopeForTest({
        command: CommandType.ERROR,
        requestId: reqIdUnknown,
        error: { code: 9876, message: "future" },
      }),
    );
    await expect(pendingUnknown).rejects.toMatchObject({
      code: 9876,
      errorName: "",
      action: ErrorAction.UNKNOWN,
      requestId: reqIdUnknown,
    });

    client.disconnect();
  });

  it("decodes all http-error-samples fixtures, rejects raw HTML proxy text, and keeps signed upload errors independent", async () => {
    const httpSamples = JSON.parse(
      fs.readFileSync(path.join(fixturesDir, "http-error-samples.json"), "utf8"),
    ) as HttpErrorSample[];

    for (const sample of httpSamples) {
      const client = new CheeseHttpClient("https://api.example.invalid", {
        fetch: async () =>
          new Response(sample.bodyJson, {
            status: sample.httpStatus,
            headers: sample.headers,
          }),
      });

      let caught: unknown;
      try {
        await client.logout("tok-1");
      } catch (err) {
        caught = err;
      }
      expect(caught).toBeInstanceOf(HttpApiError);
      const apiErr = caught as HttpApiError;
      expect(apiErr.status).toBe(sample.httpStatus);
      expect(apiErr.code).toBe(sample.expectedCode);
      expect(apiErr.errorName).toBe(sample.expectedName);
      expect(apiErr.action).toBe(sample.expectedAction);
      expect(apiErr.requestId).toBe(sample.headers["X-Request-Id"]);
      if (sample.name === "rate_limited") {
        expect(apiErr.retryAfterSeconds).toBe(60);
      }
      if (sample.name === "validation_invalid_param") {
        expect(apiErr.fieldErrors).toEqual([{ field: "groupId", code: "REQUIRED" }]);
      }
    }

    // 文案替换不影响 HTTP action 判定
    for (const text of ["", "maintenance", "无关中文包含禁言字样"]) {
      const client = new CheeseHttpClient("https://api.example.invalid", {
        fetch: async () =>
          new Response(JSON.stringify({ code: 1901, message: text, requestId: "r-mut" }), {
            status: 503,
          }),
      });
      await expect(client.logout("tok-1")).rejects.toMatchObject({
        status: 503,
        code: 1901,
        errorName: "SERVICE_MAINTENANCE",
        action: ErrorAction.BACKOFF,
        requestId: "r-mut",
      });
    }

    // 非 JSON 代理错误与空错误体禁止透传原始字节
    const proxyClient = new CheeseHttpClient("https://api.example.invalid", {
      fetch: async () =>
        new Response("<html>502 Bad Gateway SECRET_HTML</html>", {
          status: 502,
          headers: { "X-Request-Id": "proxy-502" },
        }),
    });
    let proxyErr: unknown;
    try {
      await proxyClient.logout("tok-1");
    } catch (err) {
      proxyErr = err;
    }
    expect(proxyErr).toBeInstanceOf(HttpApiError);
    expect((proxyErr as HttpApiError).code).toBe(0);
    expect((proxyErr as HttpApiError).action).toBe(ErrorAction.UNKNOWN);
    expect((proxyErr as HttpApiError).requestId).toBe("proxy-502");
    expect((proxyErr as HttpApiError).message).not.toContain("SECRET_HTML");
    expect((proxyErr as HttpApiError).message).not.toContain("<html>");

    // 未知数字码保留原值，action=UNKNOWN
    const unknownClient = new CheeseHttpClient("https://api.example.invalid", {
      fetch: async () =>
        new Response(JSON.stringify({ code: 9876, message: "future http error" }), {
          status: 502,
          headers: { "X-Request-Id": "r-9876" },
        }),
    });
    await expect(unknownClient.logout("tok-1")).rejects.toMatchObject({
      status: 502,
      code: 9876,
      errorName: "",
      action: ErrorAction.UNKNOWN,
      requestId: "r-9876",
    });

    // 签名直传存储错误独立处理，不按平台 JSON 错误解析
    const storageClient = new CheeseHttpClient("https://api.example.invalid", {
      fetch: async (input) => {
        const url = String(input);
        if (url.endsWith("/api/im/media/uploads")) {
          return new Response(
            JSON.stringify({
              mediaId: "m1",
              uploadId: "u1",
              uploadMode: "PUT",
              uploadUrl: "https://oss.example.invalid/signed",
              httpMethod: "PUT",
              expiresAtMs: Date.now() + 60_000,
            }),
            { status: 200 },
          );
        }
        if (url.startsWith("https://oss.example.invalid/signed")) {
          return new Response(`<Error><Code>AccessDenied</Code></Error>`, { status: 403 });
        }
        return new Response(null, { status: 204 });
      },
    });
    const blob = new Blob([new Uint8Array([1, 2, 3])], { type: "image/png" }) as Blob & { name?: string };
    blob.name = "a.png";
    await expect(storageClient.uploadMediaFile("tok-1", blob, "IMAGE")).rejects.toMatchObject({
      status: 403,
      code: 0,
      action: ErrorAction.UNKNOWN,
    });
  });
});

function decodeSentClientEnvelope(bytes: Uint8Array): { requestId: string } {
  // ProtoClientEnvelope: field 1 = command (varint), field 2 = request_id (len)
  let pos = 0;
  const readVarint = () => {
    let v = 0;
    let shift = 0;
    while (pos < bytes.length) {
      const b = bytes[pos++];
      v |= (b & 0x7f) << shift;
      if ((b & 0x80) === 0) return v;
      shift += 7;
    }
    throw new Error("eof");
  };
  let requestId = "";
  while (pos < bytes.length) {
    const tag = readVarint();
    const field = tag >>> 3;
    const wire = tag & 0x07;
    if (wire === 0) {
      readVarint();
    } else if (wire === 2) {
      const len = readVarint();
      const slice = bytes.slice(pos, pos + len);
      pos += len;
      if (field === 2) {
        requestId = new TextDecoder().decode(slice);
      }
    } else {
      break;
    }
  }
  return { requestId };
}
