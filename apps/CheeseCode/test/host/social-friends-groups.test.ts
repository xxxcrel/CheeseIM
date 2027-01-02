import { execFileSync } from "node:child_process";
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import { beforeEach, describe, expect, it, onTestFinished, vi } from "vitest";
import type {
  CheeseSyncEngineOptions,
  ConversationRecord,
  GroupDetailRecord,
  MessageRecord,
  RosterSnapshot,
  SyncEngineListener,
} from "@cheeseim/sdk";
import { createVscodeHarness, type MockWebviewController } from "./vscodeMock";

const { harness } = vi.hoisted(() => ({
  harness: { current: null as ReturnType<typeof createVscodeHarness> | null },
}));

vi.mock("vscode", async () => {
  const mod = await import("./vscodeMock");
  const created = mod.createVscodeHarness();
  harness.current = created;
  return created.vscodeModule;
});

import { GitReadOnlyService } from "../../src/host/git";
import { SessionController } from "../../src/host/session";
import { ViewsController } from "../../src/host/views";
import { parseHostToWebviewMessage, PROTOCOL_VERSION, type HostToWebviewMessage, type WebviewToHostMessage } from "../../src/shared/events";
import { encodeCommitShare } from "../../src/shared/shareFormat";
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
    did: "vscode-social-test",
    pid: 7,
    exp: Math.floor(Date.now() / 1000) + expOffsetSec,
  });
  return `${header}.${payload}.fakesignature123456`;
}

function makeStubProjects(): ProjectGroupService {
  return {
    getActiveContext: vi.fn(async () => null),
    getBindingForActiveContext: vi.fn(async () => null),
    manageProjectGroupsCommand: vi.fn(async () => {}),
    verifyGroupMembership: vi.fn(async () => ({
      ok: true as const,
      groupName: "研发群",
    })),
    handleGroupDismissed: vi.fn(async () => {}),
    onDidChangeBindings: vi.fn(() => ({ dispose: () => {} })),
    dispose: vi.fn(),
  };
}

function makeStubGit(): GitReadOnlyAdapter {
  return {
    isGitAvailable: vi.fn(() => true),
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

function createSocialFakeEngineFactory(initialRoster?: Partial<RosterSnapshot>) {
  const conversations: ConversationRecord[] = [];
  const messagesByConv = new Map<string, MessageRecord[]>();
  const roster: RosterSnapshot = {
    friends: [...(initialRoster?.friends ?? [])],
    incomingRequests: [...(initialRoster?.incomingRequests ?? [])],
    outgoingRequests: [...(initialRoster?.outgoingRequests ?? [])],
    groups: [...(initialRoster?.groups ?? [])],
  };

  let capturedListener: SyncEngineListener | null = null;

  let profile = { userId: "user-a", nickname: "Alice", avatarUrl: "" };
  let receiveOpt = 0;
  const sendTextMessage = vi.fn();
  const syncConversationMutations = vi.fn(async () => {});
  const http = {
    getMyProfile: vi.fn(async () => ({ ...profile })),
    updateMyProfile: vi.fn(async (_token: string, patch: { nickname?: string }) => {
      profile = { ...profile, ...patch };
      return { ...profile };
    }),
    getUserSettings: vi.fn(async () => ({ receiveOpt })),
    updateUserSettings: vi.fn(async (_token: string, value: number) => { receiveOpt = value; }),
    listOnlineDevices: vi.fn(async () => [
      { deviceId: "other-device", platformName: "Desktop", current: false,
        connectedAt: 100, lastActiveTime: 200, sessionId: "internal-session", gatewayNode: "internal-gateway" },
    ]),
    kickoffDevice: vi.fn(async () => {}),
    kickoffAll: vi.fn(async () => {}),
    revokeMessageHttp: vi.fn(async () => {}),
    listGroups: vi.fn(async () => [...roster.groups]),
    listFriends: vi.fn(async () => [...roster.friends]),
    listIncomingFriendRequests: vi.fn(async () => [...roster.incomingRequests]),
    listOutgoingFriendRequests: vi.fn(async () => [...roster.outgoingRequests]),
    sendFriendRequest: vi.fn(
      async (_token: string, friendUserId: string, requestMessage: string) => {
        roster.outgoingRequests.push({
          fromUserId: "user-a",
          toUserId: friendUserId,
          requestMessage,
          status: 0,
          handleMessage: "",
          handlerUserId: "",
          handleTime: 0,
          createTime: Date.now(),
          updatedAt: Date.now(),
        });
      },
    ),
    acceptFriendRequest: vi.fn(async (_token: string, friendUserId: string) => {
      roster.incomingRequests = roster.incomingRequests.map((r) =>
        r.fromUserId === friendUserId ? { ...r, status: 1 } : r,
      );
      if (!roster.friends.some((f) => f.userId === friendUserId)) {
        roster.friends.push({ userId: friendUserId, displayName: friendUserId });
      }
    }),
    rejectFriendRequest: vi.fn(async (_token: string, friendUserId: string) => {
      roster.incomingRequests = roster.incomingRequests.map((r) =>
        r.fromUserId === friendUserId ? { ...r, status: -1 } : r,
      );
    }),
    cancelFriendRequest: vi.fn(async (_token: string, friendUserId: string) => {
      roster.outgoingRequests = roster.outgoingRequests.filter(
        (r) => r.toUserId !== friendUserId,
      );
    }),
    createGroup: vi.fn(
      async (
        _token: string,
        payload: { groupName: string; memberUserIds: string[] },
      ): Promise<GroupDetailRecord> => {
        const groupId = `grp-${roster.groups.length + 1}`;
        roster.groups.push({ groupId, groupName: payload.groupName });
        return {
          groupId,
          groupName: payload.groupName,
          status: 0,
          groupType: 0,
          memberCount: payload.memberUserIds.length + 1,
          myRoleLevel: 2,
          myMuteEndTime: 0,
        };
      },
    ),
    setConversationSettings: vi.fn(async () => {}),
    deleteConversation: vi.fn(async () => {}),
    getGroupDetail: vi.fn(async (_token: string, groupId: string) => ({
      groupId,
      groupName: "核心研发群",
      notification: "发布公告",
      status: 0,
      groupType: 0,
      memberCount: 2,
      myRoleLevel: 2,
      myMuteEndTime: 0,
      ownerUserId: "user-a",
    })),
    listGroupMembers: vi.fn(async (_token: string, groupId: string) => [
      {
        groupId,
        userId: "user-a",
        displayName: "Alice",
        roleLevel: 2,
        muteEndTime: 0,
        joinTime: 1000,
      },
      {
        groupId,
        userId: "user-b",
        displayName: "Bob",
        roleLevel: 1,
        muteEndTime: 0,
        joinTime: 2000,
      },
    ]),
    updateGroupInfo: vi.fn(async (_token: string, groupId: string, patch: any) => ({
      groupId,
      groupName: patch.groupName || "核心研发群",
      notification: patch.notification,
      status: 0,
      groupType: 0,
      memberCount: 2,
      myRoleLevel: 2,
      myMuteEndTime: 0,
    })),
    inviteGroupMembers: vi.fn(async () => {}),
    removeGroupMembers: vi.fn(async () => {}),
    updateGroupMemberRole: vi.fn(async () => {}),
    muteGroupMember: vi.fn(async () => {}),
    updateMyGroupNickname: vi.fn(async () => {}),
    leaveGroup: vi.fn(async () => {}),
    dismissGroup: vi.fn(async () => {}),
    listBlacklist: vi.fn(async () => []),
    blockUser: vi.fn(async () => {}),
    unblockUser: vi.fn(async () => {}),
    logout: vi.fn(async () => {}),
  };

  const factory = (
    _endpoints: typeof ENDPOINTS,
    listener: SyncEngineListener,
    _options: CheeseSyncEngineOptions,
  ) => {
    capturedListener = listener;
    const engine = {
      http,
      start: vi.fn(async () => {
        listener.onConnectionChanged?.("connected", 0);
        listener.onRosterChanged?.({
          friends: [...roster.friends],
          incomingRequests: [...roster.incomingRequests],
          outgoingRequests: [...roster.outgoingRequests],
          groups: [...roster.groups],
        });
      }),
      stop: vi.fn(async () => {}),
      bootstrapHttp: vi.fn(async () => {}),
      refreshRoster: vi.fn(async () => {
        const snap: RosterSnapshot = {
          friends: [...roster.friends],
          incomingRequests: [...roster.incomingRequests],
          outgoingRequests: [...roster.outgoingRequests],
          groups: [...roster.groups],
        };
        listener.onRosterChanged?.(snap);
        return snap;
      }),
      getConversations: vi.fn(() => [...conversations]),
      getMessages: vi.fn((convId: string) => [
        ...(messagesByConv.get(convId) ?? []),
      ]),
      pullLatestMessages: vi.fn(async (convId: string) => [
        ...(messagesByConv.get(convId) ?? []),
      ]),
      loadOlderMessages: vi.fn(async () => ({ added: 0, hasMore: false })),
      ensureConversationRecord: vi.fn((conversationId: string, title?: string) => {
        const existing = conversations.find(
          (c) => c.conversationId === conversationId,
        );
        if (existing) {
          if (title) existing.title = title;
          return existing;
        }
        const isGroup = conversationId.startsWith("g:");
        const conv: ConversationRecord = {
          conversationId,
          conversationType: isGroup ? 2 : 1,
          targetId: isGroup
            ? conversationId.slice(2)
            : conversationId
                .slice(2)
                .split(":")
                .find((p) => p !== "user-a") || conversationId,
          kind: isGroup ? "group" : "direct",
          title: title || conversationId,
          subtitle: "",
          lastMessagePreview: "",
          lastMessageTime: Date.now(),
          unreadCount: 0,
          pinned: false,
          receiveOpt: 0,
          notification: false,
          readSeq: 0,
          maxSeq: 0,
          peerReadSeq: 0,
          peerDeliveredSeq: 0,
          updatedAt: Date.now(),
        };
        conversations.push(conv);
        listener.onConversationsChanged?.([...conversations]);
        return conv;
      }),
      sendTextMessage,
      syncConversationMutations,
      updateSelfProfile: vi.fn(),
      getDiagnostics: () => ({
        deviceId: "vscode-social-test", latencyMs: 35, reconnectAttempts: 2, cachedMessageCount: 3,
      }),
      sendMediaFile: vi.fn(),
      getMediaDownloadUrl: vi.fn(async (mediaId: string) => `http://127.0.0.1:18079/media/${mediaId}`),
      retryFailedMessage: vi.fn(),
      markConversationRead: vi.fn(async () => {}),
      reconcilePendingSendStatus: vi.fn(async () => {}),
    };
    return engine as any;
  };

  return {
    factory,
    http,
    roster,
    conversations,
    messagesByConv,
    sendTextMessage,
    syncConversationMutations,
    getListener: () => capturedListener,
  };
}

describe("Social IM basics: friends, requests, direct chat, and group creation", () => {
  beforeEach(() => {
    harness.current!.reset({
      "cheeseim.apiBaseUrl": ENDPOINTS.apiBaseUrl,
      "cheeseim.wsUrl": ENDPOINTS.wsUrl,
    });
  });

  async function signIn(session: SessionController, userId = "user-a") {
    const h = harness.current!;
    h.vscodeModule.window.showQuickPick.mockResolvedValueOnce({
      label: "IM Token 登录",
      mode: "token",
    });
    h.vscodeModule.window.showInputBox.mockResolvedValueOnce(
      makeFakeJwt(userId),
    );
    const ok = await session.signInInteractive();
    expect(ok).toBe(true);
  }

  function createActionHarness() {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const sdk = createSocialFakeEngineFactory();
    const session = new SessionController(ctx as any, { engineFactory: sdk.factory });
    const views = new ViewsController({
      extensionUri: ctx.extensionUri as any, session,
      projects: makeStubProjects(), git: makeStubGit(), share: makeStubShare(),
      outputChannel: h.vscodeModule.window.createOutputChannel("CheeseIM") as any,
      onManageProjectGroups: async () => {}, onShareCommit: async () => {}, onShareLog: async () => {},
    });
    onTestFinished(async () => { views.dispose(); await session.dispose(); });
    return { h, session, views, sdk };
  }

  function lastEvent<T extends HostToWebviewMessage["type"]>(view: MockWebviewController, type: T) {
    const result = parseHostToWebviewMessage(view.getPostedByType(type).at(-1));
    if (!result.ok || result.value.type !== type) throw new Error(`缺少有效的 ${type} 事件`);
    return result.value as Extract<HostToWebviewMessage, { type: T }>;
  }

  async function post<T extends WebviewToHostMessage["type"]>(
    view: MockWebviewController, type: T, payload: Extract<WebviewToHostMessage, { type: T }>["payload"],
  ) {
    const { binding, epoch } = lastEvent(view, "sessionStatus");
    await view.fireMessage({ v: PROTOCOL_VERSION, type, requestId: type, binding, epoch, payload });
  }

  async function openSettings({ h, views }: ReturnType<typeof createActionHarness>) {
    views.openSettingsPanel();
    const panel = h.getPanels().find((p) => p.viewType === "cheeseim.settings")!;
    await panel.fireMessage({
      v: PROTOCOL_VERSION, type: "ready", epoch: 0, binding: 0, requestId: "ready",
      payload: { viewKind: "settings", supportedVersion: PROTOCOL_VERSION },
    });
    return panel;
  }

  it("从已绑定会话复制、引用和撤回消息，向聊天页返回服务端拒绝原因", async () => {
    const { h, session, views, sdk } = createActionHarness();
    const conversationId = "s:user-a:user-b";
    const original: MessageRecord = {
      localId: "local-1", clientMsgId: "client-1", serverMsgId: "server-1",
      conversationId, senderId: "user-a", senderName: "Alice", receiverId: "user-b", groupId: "",
      seq: 1, contentType: 101, chatType: 1, text: "原始内容", sendTime: 100, createTime: 100,
      status: 2, deliveryState: "committed", revoked: false,
    };
    sdk.messagesByConv.set(conversationId, [
      original, { ...original, localId: "local-2", serverMsgId: "server-2", seq: 2, senderId: "user-b",
        text: "收到", replyToMsgId: original.serverMsgId, replyToPreview: original.text },
    ]);
    await signIn(session);
    await views.openConversationInView(conversationId, "chat", "Bob");
    const panel = h.getPanels()[0];
    expect(lastEvent(panel, "messages").payload.items[1]).toMatchObject({
      replyToMsgId: "server-1", replyToPreview: "原始内容",
    });
    await post(panel, "copyText", { text: original.text });
    expect(await h.vscodeModule.env.clipboard.readText()).toBe(original.text);

    await post(panel, "draft", { draftVersion: lastEvent(panel, "draftChanged").payload.draftVersion, text: "新的回复" });
    await post(panel, "sendText", {
      draftVersion: lastEvent(panel, "draftChanged").payload.draftVersion,
      replyTo: { serverMsgId: original.serverMsgId, preview: "过期的客户端预览" },
    });
    expect(sdk.sendTextMessage).toHaveBeenCalledWith(conversationId, "新的回复", {
      serverMsgId: original.serverMsgId, preview: original.text,
    });

    await post(panel, "revokeMessage", { conversationId, serverMsgId: "server-2" });
    await post(panel, "revokeMessage", { conversationId: "g:other", serverMsgId: "server-1" });
    expect(sdk.http.revokeMessageHttp).not.toHaveBeenCalled();
    sdk.http.revokeMessageHttp.mockRejectedValueOnce(new Error("已超过撤回时限"));
    await post(panel, "revokeMessage", { conversationId, serverMsgId: "server-1" });
    expect(lastEvent(panel, "error").payload.message).toContain("已超过撤回时限");
    expect(sdk.syncConversationMutations).not.toHaveBeenCalled();
    await post(panel, "revokeMessage", { conversationId, serverMsgId: "server-1" });
    expect(sdk.http.revokeMessageHttp).toHaveBeenCalledWith(expect.any(String), conversationId, "server-1");
    expect(sdk.syncConversationMutations).toHaveBeenCalledWith(conversationId);
  });

  it("个人设置持久化后刷新聊天视图，取消下线时保留设备", async () => {
    const context = createActionHarness();
    const { h, session, views, sdk } = context;
    await signIn(session);
    await views.openConversationInView("s:user-a:user-b", "chat", "Bob");
    const chat = h.getPanels()[0];
    const panel = await openSettings(context);
    const initial = lastEvent(panel, "settingsState").payload;
    expect(initial).toMatchObject({ userId: "user-a", displayName: "Alice", loading: false, deviceId: "vscode-social-test" });
    expect(initial.devices).toEqual([{ deviceId: "other-device", platformName: "Desktop", connectedAt: 100, lastActiveTime: 200, current: false }]);
    expect(initial.diagnostics.some((row) => row.value.includes("35"))).toBe(true);

    await post(panel, "updateProfile", { nickname: "新昵称" });
    expect(sdk.http.updateMyProfile).toHaveBeenCalledWith(expect.any(String), { nickname: "新昵称" });
    expect(lastEvent(panel, "settingsState").payload.displayName).toBe("新昵称");
    await post(panel, "updateSettings", { receiveOpt: 1, sendKey: "mod+enter", density: "compact" });
    expect(sdk.http.updateUserSettings).toHaveBeenCalledWith(expect.any(String), 1);
    expect(h.vscodeModule.workspace.getConfiguration("cheeseim").get("sendKey")).toBe("mod+enter");
    expect(h.vscodeModule.workspace.getConfiguration("cheeseim").get("density")).toBe("compact");
    expect(lastEvent(chat, "sessionStatus").payload).toMatchObject({ sendKey: "mod+enter", density: "compact" });
    expect(lastEvent(panel, "settingsState").payload.receiveOpt).toBe(1);

    const warning = h.vscodeModule.window.showWarningMessage;
    warning.mockResolvedValueOnce(undefined);
    await post(panel, "deviceAction", { action: "kickoff", deviceId: "other-device" });
    warning.mockResolvedValueOnce(undefined);
    await post(panel, "deviceAction", { action: "kickoffAll" });
    expect(warning).toHaveBeenCalledWith(expect.any(String), { modal: true }, "确认下线");
    expect(sdk.http.kickoffDevice).not.toHaveBeenCalled();
    expect(sdk.http.kickoffAll).not.toHaveBeenCalled();
    warning.mockResolvedValueOnce("确认下线");
    await post(panel, "deviceAction", { action: "kickoff", deviceId: "other-device" });
    expect(sdk.http.kickoffDevice).toHaveBeenCalledWith(expect.any(String), "other-device");
  });

  it("切换账号后丢弃旧设置请求的迟到响应与旧设备操作", async () => {
    const context = createActionHarness();
    const { session, sdk } = context;
    await signIn(session);
    const panel = await openSettings(context);
    const previous = lastEvent(panel, "settingsState");
    let finishOldRequest!: (value: Awaited<ReturnType<typeof sdk.http.listOnlineDevices>>) => void;
    sdk.http.listOnlineDevices.mockImplementationOnce(() => new Promise(resolve => { finishOldRequest = resolve; }));
    await post(panel, "loadSettingsState", {});
    await session.signOutInteractive();
    sdk.http.getMyProfile.mockResolvedValue({ userId: "user-b", nickname: "Bob", avatarUrl: "" });
    sdk.http.listOnlineDevices.mockResolvedValue([]);
    await signIn(session, "user-b");
    await post(panel, "loadSettingsState", {});
    finishOldRequest([{ deviceId: "old-private-device", platformName: "Desktop", current: false,
      connectedAt: 1, lastActiveTime: 2, sessionId: "internal", gatewayNode: "node" }]);
    await panel.fireMessage({
      v: PROTOCOL_VERSION, requestId: "stale-device", epoch: previous.epoch, binding: previous.binding,
      type: "deviceAction", payload: { action: "kickoffAll" },
    });
    expect(lastEvent(panel, "settingsState").payload).toMatchObject({ userId: "user-b", displayName: "Bob", devices: [] });
    expect(JSON.stringify(panel.getPostedByType("settingsState").filter((m) => m.epoch === session.getEpoch())))
      .not.toContain("old-private-device");
    expect(sdk.http.kickoffAll).not.toHaveBeenCalled();
  });

  it("adds a friend interactively and pushes updated outgoing request to webview", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const { factory, http } = createSocialFakeEngineFactory();
    const session = new SessionController(ctx as any, {
      engineFactory: factory,
    });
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
    const convView = h.resolveWebviewView("cheeseim.conversations");
    await signIn(session);

    h.vscodeModule.window.showInputBox
      .mockResolvedValueOnce("13800000002")
      .mockResolvedValueOnce("一起联调 CheeseIM");

    const ok = await session.addFriendInteractive();
    expect(ok).toBe(true);
    expect(http.sendFriendRequest).toHaveBeenCalledWith(
      expect.any(String),
      "13800000002",
      "一起联调 CheeseIM",
    );

    const rosterMsgs = convView.getPostedByType("roster");
    const latestRoster = rosterMsgs[rosterMsgs.length - 1] as any;
    expect(latestRoster.payload.outgoingRequests).toHaveLength(1);
    expect(latestRoster.payload.outgoingRequests[0].toUserId).toBe(
      "13800000002",
    );

    views.dispose();
    await session.dispose();
  });

  it("handles friendRequestAction (accept/reject/cancel) and opens direct chat from contacts", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const { factory, http } = createSocialFakeEngineFactory({
      incomingRequests: [
        {
          fromUserId: "user-b",
          toUserId: "user-a",
          requestMessage: "加个好友",
          status: 0,
          handleMessage: "",
          handlerUserId: "",
          handleTime: 0,
          createTime: 1000,
          updatedAt: 1000,
        },
        {
          fromUserId: "user-c",
          toUserId: "user-a",
          requestMessage: "hello",
          status: 0,
          handleMessage: "",
          handlerUserId: "",
          handleTime: 0,
          createTime: 2000,
          updatedAt: 2000,
        },
      ],
      outgoingRequests: [
        {
          fromUserId: "user-a",
          toUserId: "user-d",
          requestMessage: "hi",
          status: 0,
          handleMessage: "",
          handlerUserId: "",
          handleTime: 0,
          createTime: 3000,
          updatedAt: 3000,
        },
      ],
    });

    const session = new SessionController(ctx as any, {
      engineFactory: factory,
    });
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
    const convView = h.resolveWebviewView("cheeseim.conversations");
    await signIn(session);

    const epoch = session.getEpoch();
    const rosterMsgs = convView.getPostedByType("roster");
    const binding = (rosterMsgs.at(-1)?.binding as number) ?? 1;

    await convView.fireMessage({
      v: PROTOCOL_VERSION,
      type: "friendRequestAction",
      requestId: "req-acc",
      epoch,
      binding,
      payload: { action: "accept", friendUserId: "user-b" },
    });
    expect(http.acceptFriendRequest).toHaveBeenCalledWith(
      expect.any(String),
      "user-b",
    );

    await convView.fireMessage({
      v: PROTOCOL_VERSION,
      type: "friendRequestAction",
      requestId: "req-rej",
      epoch,
      binding,
      payload: { action: "reject", friendUserId: "user-c" },
    });
    expect(http.rejectFriendRequest).toHaveBeenCalledWith(
      expect.any(String),
      "user-c",
    );

    await convView.fireMessage({
      v: PROTOCOL_VERSION,
      type: "friendRequestAction",
      requestId: "req-can",
      epoch,
      binding,
      payload: { action: "cancel", friendUserId: "user-d" },
    });
    expect(http.cancelFriendRequest).toHaveBeenCalledWith(
      expect.any(String),
      "user-d",
    );

    // Open direct chat with accepted friend user-b
    await convView.fireMessage({
      v: PROTOCOL_VERSION,
      type: "openDirect",
      requestId: "req-direct",
      epoch,
      binding,
      payload: { targetUserId: "user-b", title: "Bob" },
    });

    const panels = h.getPanels();
    expect(panels).toHaveLength(1);
    const messagesEvent = panels[0].getPostedByType("messages").at(-1) as any;
    expect(messagesEvent.payload.conversationId).toBe("s:user-a:user-b");
    expect(messagesEvent.payload.kind).toBe("direct");

    views.dispose();
    await session.dispose();
  });

  it("creates a group with selected friends and extra members and opens the new group chat", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const { factory, http } = createSocialFakeEngineFactory({
      friends: [
        { userId: "user-b", displayName: "Bob" },
        { userId: "user-c", displayName: "Carol" },
      ],
    });
    const session = new SessionController(ctx as any, {
      engineFactory: factory,
    });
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

    await signIn(session);

    h.vscodeModule.window.showInputBox
      .mockResolvedValueOnce("核心研发群")
      .mockResolvedValueOnce("user-d, user-b, user-a");
    h.vscodeModule.window.showQuickPick.mockResolvedValueOnce([
      { label: "Bob", userId: "user-b" },
    ]);

    await views.createGroupCommand();

    expect(http.createGroup).toHaveBeenCalledWith(expect.any(String), {
      groupName: "核心研发群",
      memberUserIds: ["user-b", "user-d"],
    });

    const panels = h.getPanels();
    expect(panels).toHaveLength(1);
    expect(panels[0].title).toBe("核心研发群");
    const messagesEvent = panels[0].getPostedByType("messages").at(-1) as any;
    expect(messagesEvent.payload.conversationId).toBe("g:grp-1");
    expect(messagesEvent.payload.kind).toBe("group");

    // Sign out must clear roster so no previous account data remains.
    await session.signOutInteractive();
    const afterSignOut = session.getRoster();
    expect(afterSignOut.friends).toHaveLength(0);
    expect(afterSignOut.groups).toHaveLength(0);

    views.dispose();
    await session.dispose();
  });

  it("projects voice attachment payload cleanly and loads inline audio dataUrl via host proxy", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const { factory, messagesByConv } = createSocialFakeEngineFactory();
    const convId = "s:user-a:user-b";
    messagesByConv.set(convId, [
      {
        localId: "voice-msg-1",
        serverMsgId: "srv-voice-1",
        clientMsgId: "cli-voice-1",
        conversationId: convId,
        senderId: "user-b",
        senderName: "Bob",
        receiverId: "user-a",
        groupId: "",
        seq: 1,
        contentType: 103,
        chatType: 1,
        text: JSON.stringify({
          attachmentId: "med_2e57cab5b2724a98b45bd9e6a69abd86",
          fileName: "voice-20261223133210.webm",
          mimeType: "audio/webm",
          fileSize: 1326,
          durationMs: 3934,
          sha256: "282953eac6944b3df3e261bb648c28e7",
        }),
        sendTime: 1000,
        createTime: 1000,
        status: 2,
        deliveryState: "committed",
        revoked: false,
      },
    ]);

    const fakeFetch = vi.fn(async () => ({
      ok: true,
      status: 200,
      headers: {
        get: (name: string) =>
          name.toLowerCase() === "content-type"
            ? "audio/webm"
            : name.toLowerCase() === "content-length"
              ? "4"
              : null,
      },
      arrayBuffer: async () => new Uint8Array([0x1a, 0x45, 0xdf, 0xa3]).buffer,
    })) as any;

    const session = new SessionController(ctx as any, {
      engineFactory: factory,
      fetch: fakeFetch,
    });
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

    await signIn(session);
    await views.openConversationInView(convId, "chat", "Bob");

    const panel = h.getPanels()[0];
    const msgEvent = panel.getPostedByType("messages").at(-1) as any;
    expect(msgEvent.payload.items).toHaveLength(1);
    const projected = msgEvent.payload.items[0];
    expect(projected.text).toBe("[语音]");
    expect(projected.attachment).toEqual({
      kind: "voice",
      attachmentId: "med_2e57cab5b2724a98b45bd9e6a69abd86",
      fileName: "voice-20261223133210.webm",
      mimeType: "audio/webm",
      fileSize: 1326,
      durationMs: 3934,
    });

    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "loadAttachmentMedia",
      requestId: "req-audio",
      epoch: session.getEpoch(),
      binding: msgEvent.binding,
      payload: {
        localId: "voice-msg-1",
        serverMsgId: "srv-voice-1",
        variant: "original",
      },
    });

    const mediaEvent = panel.getPostedByType("attachmentMedia").at(-1) as any;
    expect(mediaEvent.payload.localId).toBe("voice-msg-1");
    expect(mediaEvent.payload.mimeType).toBe("audio/webm");
    expect(mediaEvent.payload.dataUrl).toMatch(/^data:audio\/webm;base64,/);

    views.dispose();
    await session.dispose();
  });

  it("opens native vscode.diff (1 file) and vscode.changes (multi-file) for shared commits with lazy readonly loading", async () => {
    const h = harness.current!;
    const tmpRepo = fs.mkdtempSync(path.join(os.tmpdir(), "cheeseim-diff-test-"));
    const runGit = (...args: string[]) =>
      execFileSync("git", args, { cwd: tmpRepo, encoding: "utf8" }).trim();

    try {
      runGit("init");
      runGit("config", "user.name", "Test User");
      runGit("config", "user.email", "test@example.com");
      runGit("remote", "add", "origin", "https://github.com/cheeseim/demo.git");

      // Commit 1: single file added
      fs.writeFileSync(path.join(tmpRepo, "a.ts"), "export const a = 1;\n", "utf8");
      runGit("add", "a.ts");
      runGit("commit", "-m", "feat: add a");
      const hash1 = runGit("rev-parse", "HEAD");

      // Commit 2: modify a.ts and add b.ts (2 files -> vscode.changes)
      fs.writeFileSync(path.join(tmpRepo, "a.ts"), "export const a = 2;\n", "utf8");
      fs.writeFileSync(path.join(tmpRepo, "b.ts"), "export const b = 3;\n", "utf8");
      runGit("add", "a.ts", "b.ts");
      runGit("commit", "-m", "feat: update a and add b");
      const hash2 = runGit("rev-parse", "HEAD");

      const mockRepo = {
        rootUri: h.vscodeModule.Uri.file(tmpRepo),
        inputBox: { value: "" },
        state: {
          HEAD: { type: 0, name: "main", commit: hash2 },
          refs: [],
          remotes: [
            {
              name: "origin",
              fetchUrl: "https://github.com/cheeseim/demo.git",
              isReadOnly: false,
            },
          ],
          workingTreeChanges: [],
          indexChanges: [],
          mergeChanges: [],
          onDidChange: () => ({ dispose: () => {} }),
        },
        getCommit: vi.fn(async (rev: string) => ({
          hash: rev,
          message: rev === hash2 ? "feat: update a and add b" : "feat: add a",
          parents: rev === hash2 ? [hash1] : [],
          authorDate: new Date("2027-01-01T00:00:00Z"),
        })),
        log: vi.fn(async () => []),
        show: vi.fn(async (rev: string, relPath: string) =>
          execFileSync("git", ["show", `${rev}:${relPath}`], {
            cwd: tmpRepo,
            encoding: "utf8",
          }),
        ),
      };

      h.setGitApi({
        state: "initialized",
        git: { path: "git" },
        repositories: [mockRepo],
        onDidOpenRepository: () => ({ dispose: () => {} }),
        onDidCloseRepository: () => ({ dispose: () => {} }),
        getRepository: () => mockRepo,
      });

      const git = new GitReadOnlyService();

      // 1-file commit -> vscode.diff
      const share1 = encodeCommitShare({
        repo: "github.com/cheeseim/demo",
        rev: hash1,
        subject: "feat: add a",
      });
      expect(share1.ok).toBe(true);
      await git.locateFromMessage({
        localId: "c1",
        conversationId: "g:G1",
        senderId: "user-a",
        senderName: "Alice",
        seq: 1,
        sendTime: 1000,
        text: (share1 as { ok: true; text: string }).text,
        deliveryState: "committed",
        revoked: false,
      } as MessageRecord);

      const diffCall = h.vscodeModule.commands.executeCommand.mock.calls.find(
        (c: unknown[]) => c[0] === "vscode.diff",
      );
      expect(diffCall).toBeTruthy();
      const rightDoc1 = await h.vscodeModule.workspace.openTextDocument(diffCall![2] as any);
      expect(rightDoc1.getText()).toBe("export const a = 1;\n");

      // 2-file commit -> vscode.changes
      const share2 = encodeCommitShare({
        repo: "github.com/cheeseim/demo",
        rev: hash2,
        subject: "feat: update a and add b",
      });
      expect(share2.ok).toBe(true);
      await git.locateFromMessage({
        localId: "c2",
        conversationId: "g:G1",
        senderId: "user-a",
        senderName: "Alice",
        seq: 2,
        sendTime: 2000,
        text: (share2 as { ok: true; text: string }).text,
        deliveryState: "committed",
        revoked: false,
      } as MessageRecord);

      const changesCall = h.vscodeModule.commands.executeCommand.mock.calls.find(
        (c: unknown[]) => c[0] === "vscode.changes",
      );
      expect(changesCall).toBeTruthy();
      const resources = changesCall![2] as Array<[any, any, any]>;
      expect(resources).toHaveLength(2);
      const aLeft = await h.vscodeModule.workspace.openTextDocument(resources[0][1]);
      const aRight = await h.vscodeModule.workspace.openTextDocument(resources[0][2]);
      expect(aLeft.getText()).toBe("export const a = 1;\n");
      expect(aRight.getText()).toBe("export const a = 2;\n");

      git.dispose();
    } finally {
      fs.rmSync(tmpRepo, { recursive: true, force: true });
    }
  });

  it("loads conversationDetail, updates pin/recvMsgOpt, and executes groupMemberAction & conversationAction", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const { factory, http } = createSocialFakeEngineFactory({
      groups: [{ groupId: "grp-1", groupName: "核心研发群" }],
    });
    const session = new SessionController(ctx as any, {
      engineFactory: factory,
    });
    const projects = makeStubProjects();
    (projects as any).toggleGroupBinding = vi.fn(async () => true);
    const views = new ViewsController({
      extensionUri: ctx.extensionUri as any,
      session,
      projects,
      git: makeStubGit(),
      share: makeStubShare(),
      outputChannel: h.vscodeModule.window.createOutputChannel("CheeseIM") as any,
      onManageProjectGroups: async () => {},
      onShareCommit: async () => {},
      onShareLog: async () => {},
    });

    await signIn(session);
    session.ensureGroupConversation("grp-1", "核心研发群");
    await views.openConversationInView("g:grp-1", "chat", "核心研发群");

    const panel = h.getPanels()[0];
    const msgEvent = panel.getPostedByType("messages").at(-1) as any;
    const epoch = session.getEpoch();
    const binding = msgEvent.binding;

    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "loadConversationDetail",
      requestId: "req-detail",
      epoch,
      binding,
      payload: {},
    });

    const detailEvent = panel.getPostedByType("conversationDetail").at(-1) as any;
    expect(detailEvent.payload.conversationId).toBe("g:grp-1");
    expect(detailEvent.payload.loading).toBe(false);
    expect(detailEvent.payload.groupDetail.notification).toBe("发布公告");
    expect(detailEvent.payload.members).toHaveLength(2);

    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "updateConversationPref",
      requestId: "req-pref",
      epoch,
      binding,
      payload: { pinned: true, recvMsgOpt: 1 },
    });
    expect(http.setConversationSettings).toHaveBeenCalledWith(
      expect.any(String),
      expect.objectContaining({
        conversationId: "g:grp-1",
        pinned: true,
        recvMsgOpt: 1,
      }),
    );

    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "groupMemberAction",
      requestId: "req-role",
      epoch,
      binding,
      payload: { action: "setAdmin", userId: "user-b" },
    });
    expect(http.updateGroupMemberRole).toHaveBeenCalledWith(
      expect.any(String),
      "grp-1",
      "user-b",
      3,
    );

    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "groupMemberAction",
      requestId: "req-mute",
      epoch,
      binding,
      payload: { action: "mute", userId: "user-b" },
    });
    expect(http.muteGroupMember).toHaveBeenCalledWith(
      expect.any(String),
      "grp-1",
      "user-b",
      3600,
    );

    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "conversationAction",
      requestId: "req-bind",
      epoch,
      binding,
      payload: { action: "toggleProjectBind" },
    });
    expect((projects as any).toggleGroupBinding).toHaveBeenCalledWith("grp-1");

    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "conversationAction",
      requestId: "req-del",
      epoch,
      binding,
      payload: { action: "deleteConversation" },
    });
    expect(http.deleteConversation).toHaveBeenCalledWith(
      expect.any(String),
      "g:grp-1",
    );

    views.dispose();
    await session.dispose();
  });
});
