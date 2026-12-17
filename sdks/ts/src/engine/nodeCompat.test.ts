import { describe, expect, it } from "vitest";
import {
  CheeseHttpClient,
  CheeseSyncEngine,
  CheeseWsClient,
  CommandType,
  ContentType,
  IndexedDBUserCacheStore,
  MemoryUserCacheStore,
  encodeServerEnvelopeForTest,
  encodeUtf8,
  type WebSocketLike,
  type WebSocketLikeConstructor,
} from "../index.js";

class MockNodeWebSocket implements WebSocketLike {
  static readonly OPEN = 1;
  static instances: MockNodeWebSocket[] = [];

  readyState = 1;
  binaryType = "arraybuffer";
  onopen: ((event: unknown) => void) | null = null;
  onmessage: ((event: { data: unknown }) => void) | null = null;
  onerror: ((event: unknown) => void) | null = null;
  onclose: ((event: unknown) => void) | null = null;
  readonly sentFrames: Uint8Array[] = [];
  readonly url: string;

  constructor(url: string) {
    this.url = url;
    MockNodeWebSocket.instances.push(this);
  }

  send(data: ArrayBufferLike | ArrayBufferView): void {
    if (ArrayBuffer.isView(data)) {
      this.sentFrames.push(new Uint8Array(data.buffer, data.byteOffset, data.byteLength));
    } else {
      this.sentFrames.push(new Uint8Array(data));
    }
  }

  close(): void {
    this.readyState = 3;
    this.onclose?.({});
  }

  emitOpen(): void {
    this.onopen?.({});
  }

  emitBufferMessage(frame: Uint8Array): void {
    // 模拟 Node.js ws 库下传递 Buffer（ArrayBufferView）的场景
    const buf = Buffer.from(frame);
    this.onmessage?.({ data: buf });
  }
}

describe("Node.js runtime compatibility", () => {
  it("runs without browser globals (window/document/indexedDB)", () => {
    expect(typeof window).toBe("undefined");
    expect(typeof document).toBe("undefined");
    expect(typeof indexedDB).toBe("undefined");
  });

  it("supports injected WebSocket constructor and Node Buffer frames", () => {
    MockNodeWebSocket.instances = [];
    let authedUser = "";
    let receivedText = "";

    const client = new CheeseWsClient(
      {
        onAuthenticated: (userId) => {
          authedUser = userId;
        },
        onChatMessage: (msg) => {
          receivedText = new TextDecoder().decode(msg.content);
        },
      },
      { webSocket: MockNodeWebSocket as unknown as WebSocketLikeConstructor },
    );

    client.connect("ws://127.0.0.1:5147/ws", "test-token", "node-dev-1");
    expect(MockNodeWebSocket.instances).toHaveLength(1);
    const socket = MockNodeWebSocket.instances[0];
    expect(socket.url).toBe("ws://127.0.0.1:5147/ws");

    socket.emitOpen();
    expect(socket.sentFrames).toHaveLength(1);

    socket.emitBufferMessage(
      encodeServerEnvelopeForTest({
        command: CommandType.AUTH,
        requestId: "auth-1",
        auth: { userId: "node-user-1", message: "ok" },
      }),
    );
    expect(authedUser).toBe("node-user-1");
    expect(client.getState()).toBe("connected");

    socket.emitBufferMessage(
      encodeServerEnvelopeForTest({
        command: CommandType.CHAT_RECV,
        requestId: "recv-1",
        chatMessage: {
          serverMsgId: "srv-1",
          clientMsgId: "cli-1",
          senderId: "peer-1",
          receiverId: "node-user-1",
          content: encodeUtf8("hello from node buffer"),
          contentType: ContentType.TEXT,
          chatType: 1,
          seq: 1,
        },
      }),
    );
    expect(receivedText).toBe("hello from node buffer");

    client.disconnect();
  });

  it("supports injected fetch in CheeseHttpClient and CheeseSyncEngine", async () => {
    const requestedUrls: string[] = [];
    const customFetch = async (input: RequestInfo | URL): Promise<Response> => {
      requestedUrls.push(String(input));
      return new Response(JSON.stringify({ receiveOpt: 2 }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    };

    const http = new CheeseHttpClient("http://127.0.0.1:18079", { fetch: customFetch });
    const settings = await http.getUserSettings("tok-1");
    expect(settings.receiveOpt).toBe(2);
    expect(requestedUrls).toEqual(["http://127.0.0.1:18079/api/im/user/settings"]);

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://127.0.0.1:18079", wsUrl: "ws://127.0.0.1:5147/ws" },
      {},
      {
        cacheStore: new MemoryUserCacheStore(),
        fetch: customFetch,
        webSocket: MockNodeWebSocket as unknown as WebSocketLikeConstructor,
      },
    );
    expect(engine.http.getBaseUrl()).toBe("http://127.0.0.1:18079");
  });

  it("falls back to in-memory cache in IndexedDBUserCacheStore when indexedDB is absent", async () => {
    const store = new IndexedDBUserCacheStore();
    await store.save({
      userId: "u1",
      conversations: [],
      messagesByConv: {},
      conversationCursor: { versionId: "v1", version: 1, idHash: 0 },
      controlEventCursor: 3,
      updatedAt: Date.now(),
    });
    const loaded = await store.load("u1");
    expect(loaded?.controlEventCursor).toBe(3);
    await store.clear("u1");
    expect(await store.load("u1")).toBeNull();
  });
});
