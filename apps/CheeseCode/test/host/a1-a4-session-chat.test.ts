import { beforeEach, describe, expect, it, vi } from "vitest";
import type {
  CheeseSyncEngineOptions,
  ConversationRecord,
  MessageRecord,
  SyncEngineListener,
} from "@cheeseim/sdk";
import { createVscodeHarness } from "./vscodeMock";

const { harness } = vi.hoisted(() => ({
  harness: { current: null as ReturnType<typeof createVscodeHarness> | null },
}));

vi.mock("vscode", async () => {
  const mod = await import("./vscodeMock");
  const created = mod.createVscodeHarness();
  harness.current = created;
  return created.vscodeModule;
});

import { SessionController, buildTokenSecretKey } from "../../src/host/session";
import { ViewsController } from "../../src/host/views";
import { PROTOCOL_VERSION } from "../../src/shared/events";
import type {
  GitReadOnlyAdapter,
  ProjectGroupService,
  ShareService,
} from "../../src/host/contracts";

const ENDPOINTS = {
  apiBaseUrl: "http://127.0.0.1:18079",
  wsUrl: "ws://127.0.0.1:5147/ws",
};

function makeFakeJwt(sub: string, expOffsetSec = 3600): string {
  const b64url = (obj: object) =>
    Buffer.from(JSON.stringify(obj)).toString("base64url");
  const header = b64url({ alg: "HS256", typ: "JWT" });
  const payload = b64url({
    sub,
    did: "vscode-test-device",
    pid: 7,
    exp: Math.floor(Date.now() / 1000) + expOffsetSec,
  });
  return `${header}.${payload}.fakesignature123456`;
}

function makeConv(overrides: Partial<ConversationRecord> = {}): ConversationRecord {
  const convId = overrides.conversationId ?? "g:group-1";
  const isGroup = convId.startsWith("g:");
  return {
    conversationId: convId,
    conversationType: isGroup ? 2 : 1,
    targetId: convId.slice(2),
    kind: isGroup ? "group" : "direct",
    title: isGroup ? "研发群" : "Alice",
    subtitle: "",
    lastMessagePreview: "hello",
    lastMessageTime: 1000,
    unreadCount: 0,
    pinned: false,
    receiveOpt: 0,
    notification: false,
    readSeq: 0,
    maxSeq: 1,
    peerReadSeq: 0,
    peerDeliveredSeq: 0,
    updatedAt: 1000,
    ...overrides,
  };
}

function makeMsg(overrides: Partial<MessageRecord> = {}): MessageRecord {
  return {
    localId: overrides.localId ?? "local-1",
    serverMsgId: overrides.serverMsgId ?? "srv-1",
    clientMsgId: overrides.clientMsgId ?? "cli-1",
    conversationId: overrides.conversationId ?? "g:group-1",
    senderId: overrides.senderId ?? "user-b",
    senderName: overrides.senderName ?? "Bob",
    seq: overrides.seq ?? 1,
    sendTime: overrides.sendTime ?? 1000,
    contentType: 101,
    text: overrides.text ?? "hello world",
    deliveryState: overrides.deliveryState ?? "committed",
    revoked: overrides.revoked ?? false,
    ...overrides,
  } as MessageRecord;
}

interface FakeEngineHandle {
  engine: {
    http: { listGroups: ReturnType<typeof vi.fn>; logout: ReturnType<typeof vi.fn> };
    start: ReturnType<typeof vi.fn>;
    stop: ReturnType<typeof vi.fn>;
    getConversations: ReturnType<typeof vi.fn>;
    getMessages: ReturnType<typeof vi.fn>;
    pullLatestMessages: ReturnType<typeof vi.fn>;
    loadOlderMessages: ReturnType<typeof vi.fn>;
    sendTextMessage: ReturnType<typeof vi.fn>;
    retryFailedMessage: ReturnType<typeof vi.fn>;
    markConversationRead: ReturnType<typeof vi.fn>;
    sendDeliveryAck: ReturnType<typeof vi.fn>;
    reconcilePendingSendStatus: ReturnType<typeof vi.fn>;
  };
  listener: SyncEngineListener;
  options: CheeseSyncEngineOptions;
  conversations: ConversationRecord[];
  messagesByConv: Map<string, MessageRecord[]>;
}

function createFakeEngineFactory(
  customizer?: (handle: FakeEngineHandle, index: number) => void,
) {
  const handles: FakeEngineHandle[] = [];
  const factory = (
    _endpoints: typeof ENDPOINTS,
    listener: SyncEngineListener,
    options: CheeseSyncEngineOptions,
  ) => {
    const conversations: ConversationRecord[] = [];
    const messagesByConv = new Map<string, MessageRecord[]>();
    const engine = {
      http: {
        listGroups: vi.fn(async () => []),
        logout: vi.fn(async () => {}),
      },
      start: vi.fn(async () => {
        listener.onConnectionChanged("connected");
      }),
      stop: vi.fn(async () => {}),
      getConversations: vi.fn(() => [...conversations]),
      getMessages: vi.fn((convId: string) => [...(messagesByConv.get(convId) ?? [])]),
      pullLatestMessages: vi.fn(async (convId: string) => [
        ...(messagesByConv.get(convId) ?? []),
      ]),
      loadOlderMessages: vi.fn(async () => ({ added: 0, hasMore: false })),
      sendTextMessage: vi.fn(async (convId: string, text: string) => {
        const msg = makeMsg({
          localId: `sent-${Date.now()}-${Math.random()}`,
          serverMsgId: `srv-sent-${Date.now()}`,
          clientMsgId: `cli-sent-${Date.now()}`,
          conversationId: convId,
          senderId: "user-a",
          senderName: "user-a",
          seq: (messagesByConv.get(convId)?.length ?? 0) + 1,
          text,
          deliveryState: "sent",
        });
        const list = messagesByConv.get(convId) ?? [];
        list.push(msg);
        messagesByConv.set(convId, list);
        listener.onMessagesChanged(convId);
        return msg;
      }),
      retryFailedMessage: vi.fn(async (convId: string, clientMsgId: string) => {
        const list = messagesByConv.get(convId) ?? [];
        const target = list.find((m) => m.clientMsgId === clientMsgId);
        if (!target) throw new Error("not found");
        const updated = { ...target, deliveryState: "sent" as const };
        messagesByConv.set(
          convId,
          list.map((m) => (m.clientMsgId === clientMsgId ? updated : m)),
        );
        listener.onMessagesChanged(convId);
        return updated;
      }),
      markConversationRead: vi.fn(async () => {}),
      sendDeliveryAck: vi.fn(async () => {}),
      reconcilePendingSendStatus: vi.fn(async () => {}),
    };
    const handle: FakeEngineHandle = {
      engine,
      listener,
      options,
      conversations,
      messagesByConv,
    };
    handles.push(handle);
    customizer?.(handle, handles.length - 1);
    return engine as unknown as ReturnType<
      NonNullable<Parameters<typeof SessionController["prototype"]["getEngine"]>>
    > &
      any;
  };
  return { factory, handles };
}

function makeStubProjects(): ProjectGroupService {
  return {
    getActiveContext: vi.fn(async () => null),
    getBindingForActiveContext: vi.fn(async () => null),
    manageProjectGroupsCommand: vi.fn(async () => {}),
    verifyGroupMembership: vi.fn(async () => ({ ok: true as const, groupName: "研发群" })),
    handleGroupDismissed: vi.fn(async () => {}),
    onDidChangeBindings: vi.fn(() => ({ dispose: () => {} })),
    dispose: vi.fn(),
  };
}

function makeStubGit(): GitReadOnlyAdapter {
  return {
    isGitAvailable: vi.fn(() => false),
    getRepositoryForFile: vi.fn(async () => null),
    locateFromMessage: vi.fn(async () => {}),
    listRecentCommits: vi.fn(async () => []),
    dispose: vi.fn(),
  };
}

function makeStubShare(): ShareService {
  return {
    shareSelectionCommand: vi.fn(async () => {}),
    shareCommitCommand: vi.fn(async () => {}),
    shareLogCommand: vi.fn(async () => {}),
    cancelPreview: vi.fn(),
    editLogPreview: vi.fn(),
    invalidateAllPreviews: vi.fn(),
    dispose: vi.fn(),
  };
}

function mockTokenLogin(h: ReturnType<typeof createVscodeHarness>, token: string): void {
  h.vscodeModule.window.showQuickPick.mockResolvedValueOnce({
    label: "IM Token 登录",
    mode: "token",
  });
  h.vscodeModule.window.showInputBox.mockResolvedValueOnce(token);
}

describe("A1–A4 Host Integration: Session, Chat, Read-Receipt, Sync", () => {
  beforeEach(() => {
    harness.current!.reset({
      "cheeseim.apiBaseUrl": ENDPOINTS.apiBaseUrl,
      "cheeseim.wsUrl": ENDPOINTS.wsUrl,
    });
  });

  // ---------------------------------------------------------------------------
  // A1
  // ---------------------------------------------------------------------------
  it("A1: dual-view concurrent open triggers only 1 engine startup", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const token = makeFakeJwt("user-a");
    await ctx.secrets.store(buildTokenSecretKey(ENDPOINTS, "user-a"), token);
    await ctx.globalState.update("cheeseim.activeAccountRef", {
      ...ENDPOINTS,
      userId: "user-a",
    });

    const { factory, handles } = createFakeEngineFactory((handle) => {
      handle.engine.start.mockImplementation(async () => {
        await new Promise((r) => setTimeout(r, 20));
        handle.conversations.push(makeConv());
        handle.listener.onConnectionChanged("connected");
      });
    });

    const session = new SessionController(ctx as any, { engineFactory: factory });
    const views = new ViewsController({
      extensionUri: ctx.extensionUri as any,
      session,
      projects: makeStubProjects(),
      git: makeStubGit(),
      share: makeStubShare(),
      outputChannel: h.vscodeModule.window.createOutputChannel("CheeseIM") as any,
      onManageProjectGroups: async () => {},
      onShareCommit: async () => {},
      onShareLog: async () => {},
    });

    h.vscodeModule.window.registerWebviewViewProvider(
      "cheeseim.conversations",
      views.conversationsProvider as any,
    );
    h.vscodeModule.window.registerWebviewViewProvider(
      "cheeseim.sideChat",
      views.sideChatProvider as any,
    );

    // Concurrently resolve both views.
    h.resolveWebviewView("cheeseim.conversations");
    h.resolveWebviewView("cheeseim.sideChat");
    await new Promise((r) => setTimeout(r, 50));

    expect(handles.length).toBe(1);
    expect(session.isConnected()).toBe(true);
    expect(session.getConversations().length).toBe(1);

    views.dispose();
    await session.dispose();
  });

  it("A1: HTTP returns conversations before WS AUTH fails -> zero exposed & token not saved", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const token = makeFakeJwt("user-fail");
    mockTokenLogin(h, token);

    const { factory } = createFakeEngineFactory((handle) => {
      handle.engine.start.mockImplementation(async () => {
        handle.conversations.push(makeConv({ conversationId: "g:secret-group" }));
        // Simulate HTTP returning conversations BEFORE WS AUTH fails.
        handle.listener.onConversationsChanged();
        handle.listener.onCommandError({
          code: "AUTH_FAILED",
          message: "Token rejected by WS gateway",
        } as any);
      });
    });

    const session = new SessionController(ctx as any, { engineFactory: factory });
    const ok = await session.signInInteractive();

    expect(ok).toBe(false);
    expect(session.getConversations()).toEqual([]);
    expect(session.isConnected()).toBe(false);
    expect(h.getSecretStore().size).toBe(0);
    expect(session.getSnapshot().phase).toBe("auth_error");

    await session.dispose();
  });

  it("A1: account switch increments epoch -> stale pagination callback cannot mutate new view or secrets", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const tokenA = makeFakeJwt("user-a");
    const tokenB = makeFakeJwt("user-b");

    let resolveStaleOlder!: (v: { added: number; hasMore: boolean }) => void;
    const { factory, handles } = createFakeEngineFactory((handle, idx) => {
      handle.conversations.push(
        makeConv({
          conversationId: idx === 0 ? "g:conv-a" : "g:conv-b",
          title: idx === 0 ? "Group A" : "Group B",
        }),
      );
      if (idx === 0) {
        handle.engine.loadOlderMessages.mockImplementation(
          () =>
            new Promise<{ added: number; hasMore: boolean }>((resolve) => {
              resolveStaleOlder = resolve;
            }),
        );
      }
    });

    const session = new SessionController(ctx as any, { engineFactory: factory });
    mockTokenLogin(h, tokenA);
    expect(await session.signInInteractive()).toBe(true);
    const epochA = session.getEpoch();

    // Start slow pagination on epoch A.
    const olderPromise = session.loadOlderMessages("g:conv-a");

    // Switch account to B -> increments epoch.
    mockTokenLogin(h, tokenB);
    expect(await session.signInInteractive()).toBe(true);
    const epochB = session.getEpoch();
    expect(epochB).toBeGreaterThan(epochA);

    // Resolve stale epoch A pagination after switch.
    handles[0].messagesByConv.set("g:conv-a", [makeMsg({ conversationId: "g:conv-a", seq: 1 })]);
    resolveStaleOlder({ added: 1, hasMore: true });
    const olderRes = await olderPromise;

    expect(olderRes).toEqual({ added: 0, hasMore: false, reachedLocalLimit: false });
    expect(session.getSnapshot().userId).toBe("user-b");
    expect(session.getConversations().map((c) => c.conversationId)).toEqual(["g:conv-b"]);

    await session.dispose();
  });

  // ---------------------------------------------------------------------------
  // A2
  // ---------------------------------------------------------------------------
  it("A2: focus-locked draft rejects unfocused view with old draftVersion (conflict: true)", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const token = makeFakeJwt("user-a");

    const { factory } = createFakeEngineFactory((handle) => {
      handle.conversations.push(makeConv({ conversationId: "g:shared", title: "Shared" }));
      handle.messagesByConv.set("g:shared", [makeMsg({ conversationId: "g:shared", seq: 1 })]);
    });

    const session = new SessionController(ctx as any, { engineFactory: factory });
    mockTokenLogin(h, token);
    await session.signInInteractive();

    const views = new ViewsController({
      extensionUri: ctx.extensionUri as any,
      session,
      projects: makeStubProjects(),
      git: makeStubGit(),
      share: makeStubShare(),
      outputChannel: h.vscodeModule.window.createOutputChannel("CheeseIM") as any,
      onManageProjectGroups: async () => {},
      onShareCommit: async () => {},
      onShareLog: async () => {},
    });
    h.vscodeModule.window.registerWebviewViewProvider(
      "cheeseim.sideChat",
      views.sideChatProvider as any,
    );
    const sideView = h.resolveWebviewView("cheeseim.sideChat");
    await views.openConversationInView("g:shared", "chat", "Shared");
    await views.openConversationInView("g:shared", "sideChat", "Shared");
    const panel = h.getPanels()[0];

    const epoch = session.getEpoch();
    const chatDraftMsgs = () => panel.getPostedByType("draftChanged");
    const sideDraftMsgs = () => sideView.getPostedByType("draftChanged");
    const chatBinding = (chatDraftMsgs().at(-1)?.binding as number) ?? 1;
    const sideBinding = (sideDraftMsgs().at(-1)?.binding as number) ?? 1;

    // Focus panel and write draft v0 -> v1.
    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "focus",
      requestId: "r1",
      epoch,
      binding: chatBinding,
      payload: { focused: true },
    });
    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "draft",
      requestId: "r2",
      epoch,
      binding: chatBinding,
      payload: { draftVersion: 0, text: "focused draft" },
    });

    // Unfocused sideChat tries to overwrite with old draftVersion=0.
    await sideView.fireMessage({
      v: PROTOCOL_VERSION,
      type: "draft",
      requestId: "r3",
      epoch,
      binding: sideBinding,
      payload: { draftVersion: 0, text: "stale overwrite" },
    });

    const lastSideDraft = sideDraftMsgs().at(-1)?.payload as Record<string, unknown>;
    expect(lastSideDraft.conflict).toBe(true);
    expect(lastSideDraft.text).toBe("focused draft");
    expect(lastSideDraft.draftVersion).toBe(1);

    views.dispose();
    await session.dispose();
  });

  it("A2: sendText consumes draftVersion atomically (double-send sends once)", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const token = makeFakeJwt("user-a");

    const { factory, handles } = createFakeEngineFactory((handle) => {
      handle.conversations.push(makeConv({ conversationId: "g:s1", title: "S1" }));
    });

    const session = new SessionController(ctx as any, { engineFactory: factory });
    mockTokenLogin(h, token);
    await session.signInInteractive();

    const views = new ViewsController({
      extensionUri: ctx.extensionUri as any,
      session,
      projects: makeStubProjects(),
      git: makeStubGit(),
      share: makeStubShare(),
      outputChannel: h.vscodeModule.window.createOutputChannel("CheeseIM") as any,
      onManageProjectGroups: async () => {},
      onShareCommit: async () => {},
      onShareLog: async () => {},
    });
    await views.openConversationInView("g:s1", "chat", "S1");
    const panel = h.getPanels()[0];
    const epoch = session.getEpoch();
    const binding = (panel.getPostedByType("draftChanged").at(-1)?.binding as number) ?? 1;

    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "draft",
      requestId: "d1",
      epoch,
      binding,
      payload: { draftVersion: 0, text: "hello once" },
    });

    // Double-send with the SAME draftVersion=1.
    await Promise.all([
      panel.fireMessage({
        v: PROTOCOL_VERSION,
        type: "sendText",
        requestId: "s1",
        epoch,
        binding,
        payload: { draftVersion: 1 },
      }),
      panel.fireMessage({
        v: PROTOCOL_VERSION,
        type: "sendText",
        requestId: "s2",
        epoch,
        binding,
        payload: { draftVersion: 1 },
      }),
    ]);

    expect(handles[0].engine.sendTextMessage).toHaveBeenCalledTimes(1);
    expect(handles[0].engine.sendTextMessage).toHaveBeenCalledWith("g:s1", "hello once");

    views.dispose();
    await session.dispose();
  });

  it("A2: loadOlderMessages stops at hasMore=false and flags reachedLocalLimit at 200-msg cap", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const token = makeFakeJwt("user-a");

    const window200 = Array.from({ length: 200 }, (_, i) =>
      makeMsg({ localId: `l-${i}`, serverMsgId: `s-${i}`, seq: 50 + i }),
    );

    const { factory, handles } = createFakeEngineFactory((handle) => {
      handle.conversations.push(makeConv({ conversationId: "g:hist" }));
      handle.messagesByConv.set("g:hist", window200);
      handle.engine.loadOlderMessages
        .mockResolvedValueOnce({ added: 20, hasMore: true }) // earliest seq stays 50 -> stalled at 200
        .mockResolvedValueOnce({ added: 0, hasMore: false });
    });

    const session = new SessionController(ctx as any, { engineFactory: factory });
    mockTokenLogin(h, token);
    await session.signInInteractive();

    const first = await session.loadOlderMessages("g:hist");
    expect(first.hasMore).toBe(false);
    expect(first.reachedLocalLimit).toBe(true);

    const second = await session.loadOlderMessages("g:hist");
    expect(second.hasMore).toBe(false);
    expect(handles[0].engine.loadOlderMessages).toHaveBeenCalledTimes(2);

    await session.dispose();
  });

  // ---------------------------------------------------------------------------
  // A3
  // ---------------------------------------------------------------------------
  it("A3: CHAT_READ fires ONLY when all 5 conditions hold; autoDeliveryAck tracks persistent cacheStore", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const token = makeFakeJwt("user-a");

    const { factory, handles } = createFakeEngineFactory((handle) => {
      handle.conversations.push(makeConv({ conversationId: "g:read1", maxSeq: 5 }));
      handle.messagesByConv.set("g:read1", [
        makeMsg({ conversationId: "g:read1", seq: 4 }),
        makeMsg({ conversationId: "g:read1", seq: 5 }),
      ]);
    });

    const session = new SessionController(ctx as any, { engineFactory: factory });
    mockTokenLogin(h, token);
    await session.signInInteractive();

    // Without globalStorageUri (memory fallback), autoDeliveryAck stays false.
    expect(handles[0].options.autoDeliveryAck).toBe(false);

    // With globalStorageUri (FileUserCacheStore), autoDeliveryAck is enabled.
    const persistentCtx = h.createExtensionContext("/mock/extension", "/mock/global-storage");
    const persistentSession = new SessionController(persistentCtx as any, { engineFactory: factory });
    mockTokenLogin(h, token);
    await persistentSession.signInInteractive();
    expect(handles[1].options.autoDeliveryAck).toBe(true);
    expect(handles[1].options.cacheStore?.constructor?.name).toBe("FileUserCacheStore");
    await persistentSession.dispose();

    const views = new ViewsController({
      extensionUri: ctx.extensionUri as any,
      session,
      projects: makeStubProjects(),
      git: makeStubGit(),
      share: makeStubShare(),
      outputChannel: h.vscodeModule.window.createOutputChannel("CheeseIM") as any,
      onManageProjectGroups: async () => {},
      onShareCommit: async () => {},
      onShareLog: async () => {},
    });
    await views.openConversationInView("g:read1", "chat", "Read Test");
    const panel = h.getPanels()[0];
    const epoch = session.getEpoch();
    const lastMsgPayload = panel.getPostedByType("messages").at(-1)!;
    const binding = lastMsgPayload.binding as number;
    const revision = lastMsgPayload.revision as number;

    // 1. Blurred window -> no read.
    h.setWindowFocused(false);
    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "focus",
      requestId: "f1",
      epoch,
      binding,
      payload: { focused: true },
    });
    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "atBottom",
      requestId: "b1",
      epoch,
      binding,
      payload: { atBottom: true, renderedMaxSeq: 5, revision },
    });
    expect(handles[0].engine.markConversationRead).not.toHaveBeenCalled();

    // 2. Hidden panel (while window is focused) -> no read.
    panel.setViewState(false, false);
    h.setWindowFocused(true);
    expect(handles[0].engine.markConversationRead).not.toHaveBeenCalled();

    // 3. Visible & focused, but scrolled up -> no read.
    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "atBottom",
      requestId: "b2",
      epoch,
      binding,
      payload: { atBottom: false, renderedMaxSeq: 5, revision },
    });
    panel.setViewState(true, true);
    expect(handles[0].engine.markConversationRead).not.toHaveBeenCalled();

    // 4. Render-lagging (stale revision / renderedMaxSeq < sdkMaxSeq) -> no read.
    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "atBottom",
      requestId: "b3",
      epoch,
      binding,
      payload: { atBottom: true, renderedMaxSeq: 4, revision: revision - 1 },
    });
    expect(handles[0].engine.markConversationRead).not.toHaveBeenCalled();

    // 5. All 5 conditions hold: window focused + visible + view focused + atBottom + caught-up.
    const latestRevision = panel.getPostedByType("messages").at(-1)!.revision as number;
    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "atBottom",
      requestId: "b4",
      epoch,
      binding,
      payload: { atBottom: true, renderedMaxSeq: 5, revision: latestRevision },
    });
    await new Promise((r) => setTimeout(r, 10));

    expect(handles[0].engine.markConversationRead).toHaveBeenCalledTimes(1);
    expect(handles[0].engine.markConversationRead).toHaveBeenCalledWith("g:read1");
    // Simulate live push + history pull and confirm zero CHAT_DELIVERY acks.
    handles[0].listener.onIncomingMessage?.(makeMsg({ conversationId: "g:read1", seq: 6 }));
    await session.openConversation("g:read1");
    expect(handles[0].engine.sendDeliveryAck).toHaveBeenCalledTimes(0);

    views.dispose();
    await session.dispose();
  });

  // ---------------------------------------------------------------------------
  // A4
  // ---------------------------------------------------------------------------
  it("A4: duplicate push replay yields 1 row; committed preserves identity; reject notifies without bubble", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const token = makeFakeJwt("user-a");

    const committed = makeMsg({
      localId: "cli-orig",
      serverMsgId: "srv-99",
      clientMsgId: "cli-orig",
      conversationId: "g:a4",
      senderId: "user-a",
      seq: 99,
      text: "ordered msg",
      deliveryState: "committed",
    });

    const { factory, handles } = createFakeEngineFactory((handle) => {
      handle.conversations.push(makeConv({ conversationId: "g:a4", unreadCount: 0, maxSeq: 99 }));
      handle.messagesByConv.set("g:a4", [committed]);
    });

    const session = new SessionController(ctx as any, { engineFactory: factory });
    mockTokenLogin(h, token);
    await session.signInInteractive();

    // Duplicate push replay via onIncomingMessage must NOT append duplicate rows.
    handles[0].listener.onIncomingMessage?.(committed);
    handles[0].listener.onIncomingMessage?.(committed);
    handles[0].listener.onMessagesChanged("g:a4");

    const msgs = session.getMessages("g:a4");
    expect(msgs.length).toBe(1);
    expect(msgs[0].serverMsgId).toBe("srv-99");
    expect(msgs[0].clientMsgId).toBe("cli-orig");

    // broker_accepted + MESSAGE_SEND_REJECTED -> error notification without adding bubble or unread.
    handles[0].listener.onMessageSendRejected({
      code: 403,
      reason: "forbidden in group",
    } as any);
    expect(h.vscodeModule.window.showErrorMessage).toHaveBeenCalledWith(
      expect.stringContaining("forbidden in group"),
    );
    expect(session.getMessages("g:a4").length).toBe(1);
    expect(session.getConversations()[0].unreadCount).toBe(0);

    await session.dispose();
  });

  it("A4: failed message retry preserves clientMsgId; reconnect catch-up fetches single missed offline message", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const token = makeFakeJwt("user-a");

    const failedMsg = makeMsg({
      localId: "local-fail",
      serverMsgId: undefined,
      clientMsgId: "cli-retry-keep",
      conversationId: "g:a4r",
      senderId: "user-a",
      seq: 0,
      text: "retry me",
      deliveryState: "failed",
    });

    const { factory, handles } = createFakeEngineFactory((handle) => {
      handle.conversations.push(makeConv({ conversationId: "g:a4r", maxSeq: 10 }));
      handle.messagesByConv.set("g:a4r", [
        makeMsg({ conversationId: "g:a4r", seq: 10, text: "before offline" }),
        failedMsg,
      ]);
    });

    const session = new SessionController(ctx as any, { engineFactory: factory });
    mockTokenLogin(h, token);
    await session.signInInteractive();

    // Open conversation so it's tracked for reconnect catch-up.
    await session.openConversation("g:a4r");

    // Retry preserves clientMsgId.
    const retried = await session.retryFailedMessage("g:a4r", "cli-retry-keep");
    expect(retried.clientMsgId).toBe("cli-retry-keep");
    expect(handles[0].engine.retryFailedMessage).toHaveBeenCalledWith(
      "g:a4r",
      "cli-retry-keep",
    );

    // Simulate reconnect with 1 missed offline message (maxSeq 11 > localMax 10).
    handles[0].engine.pullLatestMessages.mockClear();
    handles[0].listener.onConnectionChanged("disconnected");
    handles[0].conversations[0] = makeConv({ conversationId: "g:a4r", maxSeq: 11 });
    handles[0].engine.pullLatestMessages.mockImplementationOnce(async (convId: string) => {
      const list = handles[0].messagesByConv.get(convId) ?? [];
      list.push(makeMsg({ conversationId: convId, seq: 11, text: "single missed offline" }));
      handles[0].messagesByConv.set(convId, list);
      return list;
    });
    handles[0].listener.onConnectionChanged("connected");
    await new Promise((r) => setTimeout(r, 20));

    expect(handles[0].engine.pullLatestMessages).toHaveBeenCalledTimes(1);
    expect(handles[0].engine.pullLatestMessages).toHaveBeenCalledWith("g:a4r");
    expect(session.getMessages("g:a4r").some((m) => m.text === "single missed offline")).toBe(true);

    await session.dispose();
  });

  // ---------------------------------------------------------------------------
  // Phone dev/mock login (CheeseWeb-compatible)
  // ---------------------------------------------------------------------------
  it("phone dev login: syncs user, issues token with persistent vscode deviceId, remembers lastPhone, confirms WS AUTH", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const configuredSecret = "test-dev-server-secret-configured-in-settings";
    h.setConfig("cheeseim.devServerApiSecret", configuredSecret);
    const phone = "13800001234";
    const issuedToken = makeFakeJwt(phone);
    const expireAt = Date.now() + 3600_000;
    const fetchCalls: Array<{ url: string; headers: Record<string, string>; body: string }> = [];

    const mockFetch = vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = String(input);
      const headers = (init?.headers ?? {}) as Record<string, string>;
      const body = String(init?.body ?? "");
      fetchCalls.push({ url, headers, body });

      if (url.endsWith("/api/server/users/sync")) {
        return new Response(null, { status: 204 });
      }
      if (url.endsWith("/api/server/tokens")) {
        return new Response(
          JSON.stringify({ token: issuedToken, expireAt, nickname: "测试用户1234" }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      throw new Error(`Unexpected fetch URL: ${url}`);
    });

    h.vscodeModule.window.showQuickPick.mockResolvedValueOnce({
      label: "手机号登录（测试模式）",
      mode: "phone",
    });
    h.vscodeModule.window.showInputBox
      .mockResolvedValueOnce(phone)
      .mockResolvedValueOnce(phone.slice(-6));

    const { factory, handles } = createFakeEngineFactory((handle) => {
      handle.conversations.push(makeConv({ conversationId: "g:dev-phone" }));
    });

    const session = new SessionController(ctx as any, {
      engineFactory: factory,
      fetch: mockFetch as any,
    });
    const ok = await session.signInInteractive();

    expect(ok).toBe(true);
    expect(session.isConnected()).toBe(true);
    expect(session.getSnapshot().userId).toBe(phone);
    expect(session.getSnapshot().displayName).toBe("测试用户1234");
    expect(fetchCalls.length).toBe(2);
    expect(fetchCalls[0].url).toBe(`${ENDPOINTS.apiBaseUrl}/api/server/users/sync`);
    expect(fetchCalls[1].url).toBe(`${ENDPOINTS.apiBaseUrl}/api/server/tokens`);
    expect(fetchCalls[1].headers["X-IM-Server-Secret"]).toBe(configuredSecret);

    const deviceId = ctx.globalState.get<string>("cheeseim.deviceId.v1");
    expect(deviceId).toMatch(/^vscode-[0-9a-f]{8}$/);
    expect(ctx.globalState.setKeysForSync).not.toHaveBeenCalled();
    expect(ctx.globalState.get<string>("cheeseim.lastPhone.v1")).toBe(phone);
    expect(h.getSecretStore().get(buildTokenSecretKey(ENDPOINTS, phone))).toBe(issuedToken);

    const startArg = handles[0].engine.start.mock.calls[0][0];
    expect(startArg.loginMode).toBe("phone");
    expect(startArg.deviceId).toBe(deviceId);

    await session.dispose();
  });

  it("phone dev login: error 1009 mentions cheeseim.devServerApiSecret and preserves existing credentials", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    h.setConfig("cheeseim.devServerApiSecret", "test-dev-server-secret-wrong");
    const existingToken = makeFakeJwt("existing-user");
    const existingKey = buildTokenSecretKey(ENDPOINTS, "existing-user");
    await ctx.secrets.store(existingKey, existingToken);
    await ctx.globalState.update("cheeseim.activeAccountRef", {
      ...ENDPOINTS,
      userId: "existing-user",
    });

    const mockFetch = vi.fn(async () => {
      return new Response(
        JSON.stringify({ code: 1009, msg: "invalid server api secret", data: null }),
        { status: 401, headers: { "content-type": "application/json" } },
      );
    });

    h.vscodeModule.window.showQuickPick.mockResolvedValueOnce({
      label: "手机号登录（测试模式）",
      mode: "phone",
    });
    h.vscodeModule.window.showInputBox
      .mockResolvedValueOnce("13900005678")
      .mockResolvedValueOnce("005678");

    const { factory } = createFakeEngineFactory();
    const session = new SessionController(ctx as any, {
      engineFactory: factory,
      fetch: mockFetch as any,
    });
    const ok = await session.signInInteractive();

    expect(ok).toBe(false);
    expect(h.vscodeModule.window.showErrorMessage).toHaveBeenCalledWith(
      expect.stringContaining("cheeseim.devServerApiSecret"),
    );
    expect(h.getSecretStore().get(existingKey)).toBe(existingToken);

    await session.dispose();
  });

  it("phone dev login: missing cheeseim.devServerApiSecret fails locally without calling fetch and preserves credentials", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const existingToken = makeFakeJwt("existing-user");
    const existingKey = buildTokenSecretKey(ENDPOINTS, "existing-user");
    await ctx.secrets.store(existingKey, existingToken);
    await ctx.globalState.update("cheeseim.activeAccountRef", {
      ...ENDPOINTS,
      userId: "existing-user",
    });
    const mockFetch = vi.fn();

    h.vscodeModule.window.showQuickPick.mockResolvedValueOnce({
      label: "手机号登录（测试模式）",
      mode: "phone",
    });
    h.vscodeModule.window.showInputBox
      .mockResolvedValueOnce("13900005678")
      .mockResolvedValueOnce("005678");

    const { factory } = createFakeEngineFactory();
    const session = new SessionController(ctx as any, {
      engineFactory: factory,
      fetch: mockFetch as any,
    });
    const ok = await session.signInInteractive();

    expect(ok).toBe(false);
    expect(mockFetch).not.toHaveBeenCalled();
    expect(h.vscodeModule.window.showErrorMessage).toHaveBeenCalledWith(
      expect.stringContaining("cheeseim.devServerApiSecret"),
    );
    expect(h.vscodeModule.window.showErrorMessage).toHaveBeenCalledWith(
      expect.stringContaining("Token"),
    );
    expect(h.getSecretStore().get(existingKey)).toBe(existingToken);

    await session.dispose();
  });

  it("phone dev login: wrong last-6-digits password fails locally without calling fetch", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const mockFetch = vi.fn();

    h.vscodeModule.window.showQuickPick.mockResolvedValueOnce({
      label: "手机号登录（测试模式）",
      mode: "phone",
    });
    h.vscodeModule.window.showInputBox
      .mockResolvedValueOnce("13900005678")
      .mockResolvedValueOnce("999999");

    const { factory } = createFakeEngineFactory();
    const session = new SessionController(ctx as any, {
      engineFactory: factory,
      fetch: mockFetch as any,
    });
    const ok = await session.signInInteractive();

    expect(ok).toBe(false);
    expect(mockFetch).not.toHaveBeenCalled();
    expect(h.vscodeModule.window.showErrorMessage).toHaveBeenCalledWith(
      expect.stringContaining("后 6 位"),
    );

    await session.dispose();
  });
});
