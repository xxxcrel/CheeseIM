import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { ConversationRecord, GroupRecord, MessageRecord } from "@cheeseim/sdk";
import {
  Uri,
  Selection,
  createMockTextDocument,
  createVscodeHarness,
  type MockGitRepo,
} from "./vscodeMock";

const { harness } = vi.hoisted(() => ({
  harness: { current: null as ReturnType<typeof createVscodeHarness> | null },
}));

vi.mock("vscode", async () => {
  const mod = await import("./vscodeMock");
  const created = mod.createVscodeHarness();
  harness.current = created;
  return created.vscodeModule;
});

import {
  BINDINGS_STORAGE_KEY,
  ProjectGroupStore,
  buildBindingStorageKey,
} from "../../src/host/projects";
import { GitReadOnlyService, READONLY_SCHEME } from "../../src/host/git";
import { ShareController } from "../../src/host/share";
import { ViewsController } from "../../src/host/views";
import {
  DEFAULT_MAX_MESSAGE_BYTES,
  encodeCodeShare,
  encodeCommitShare,
} from "../../src/shared/shareFormat";
import { PROTOCOL_VERSION } from "../../src/shared/events";
import type { SessionService, SharePreviewSink } from "../../src/host/contracts";

const ENDPOINTS = {
  apiBaseUrl: "http://127.0.0.1:18079",
  wsUrl: "ws://127.0.0.1:5147/ws",
};
const COMMIT_C1 = "1111111111111111111111111111111111111111";
const COMMIT_C2 = "2222222222222222222222222222222222222222";
const REPO_KEY = "github.com/cheeseim/demo";

function createMockSession(overrides: {
  conversations?: ConversationRecord[];
  groups?: GroupRecord[];
  messages?: Record<string, MessageRecord[]>;
  listGroupsImpl?: () => Promise<GroupRecord[]>;
}) {
  const dismissedListeners = new Set<(groupId: string, name?: string) => void>();
  const stateListeners = new Set<() => void>();
  const msgListeners = new Set<(convId: string) => void>();
  const sendText = vi.fn(async (convId: string, text: string) => ({
    localId: "sent-1",
    serverMsgId: "srv-sent-1",
    clientMsgId: "cli-sent-1",
    conversationId: convId,
    senderId: "user-a",
    senderName: "Alice",
    seq: 1,
    sendTime: Date.now(),
    contentType: 101,
    text,
    deliveryState: "sent",
    revoked: false,
  }) as MessageRecord);

  const session: SessionService = {
    getEpoch: () => 1,
    getSnapshot: () => ({
      epoch: 1,
      phase: "connected",
      userId: "user-a",
      displayName: "Alice",
      endpoints: ENDPOINTS,
      endpointsConfigured: true,
    }),
    isConnected: () => true,
    getToken: () => "tok",
    getEngine: () => null,
    getConversations: () => overrides.conversations ?? [],
    getMessages: (convId: string) => overrides.messages?.[convId] ?? [],
    ensureStarted: vi.fn(async () => {}),
    signInInteractive: vi.fn(async () => true),
    signOutInteractive: vi.fn(async () => {}),
    openConversation: vi.fn(async (convId: string) => overrides.messages?.[convId] ?? []),
    loadOlderMessages: vi.fn(async () => ({ added: 0, hasMore: false, reachedLocalLimit: false })),
    sendText,
    retryFailedMessage: vi.fn(),
    listJoinedGroups: vi.fn(
      overrides.listGroupsImpl ?? (async () => overrides.groups ?? []),
    ),
    ensureGroupConversation: vi.fn((gid: string, name: string) => ({
      conversationId: `g:${gid}`,
      conversationType: 2,
      targetId: gid,
      kind: "group",
      title: name,
      subtitle: "",
      lastMessagePreview: "",
      lastMessageTime: 1000,
      unreadCount: 0,
      pinned: false,
      receiveOpt: 0,
      notification: false,
      readSeq: 0,
      maxSeq: 0,
      peerReadSeq: 0,
      peerDeliveredSeq: 0,
      updatedAt: 1000,
    })),
    setActiveReadConversation: vi.fn(),
    markReadUpTo: vi.fn(async () => {}),
    onStateChange: (l) => {
      stateListeners.add(l);
      return { dispose: () => stateListeners.delete(l) };
    },
    onMessagesChange: (l) => {
      msgListeners.add(l);
      return { dispose: () => msgListeners.delete(l) };
    },
    onGroupDismissed: (l) => {
      dismissedListeners.add(l);
      return { dispose: () => dismissedListeners.delete(l) };
    },
    dispose: vi.fn(async () => {}),
  };

  return {
    session,
    sendText,
    fireGroupDismissed: (groupId: string) => {
      for (const l of dismissedListeners) l(groupId);
    },
  };
}

function makeGroupConv(id: string, title: string): ConversationRecord {
  return {
    conversationId: `g:${id}`,
    conversationType: 2,
    targetId: id,
    kind: "group",
    title,
    subtitle: "",
    lastMessagePreview: "",
    lastMessageTime: 1000,
    unreadCount: 0,
    pinned: false,
    receiveOpt: 0,
    notification: false,
    readSeq: 0,
    maxSeq: 0,
    peerReadSeq: 0,
    peerDeliveredSeq: 0,
    updatedAt: 1000,
  };
}

describe("A5–A8 Host Integration: Project Groups, Share Safety, Read-Only Locate", () => {
  let tmpDir: string;
  let repoRoot: string;
  let filePath: string;
  let envFilePath: string;
  let outsideFilePath: string;
  let symlinkPath: string;

  beforeEach(() => {
    harness.current!.reset({
      "cheeseim.apiBaseUrl": ENDPOINTS.apiBaseUrl,
      "cheeseim.wsUrl": ENDPOINTS.wsUrl,
      "cheeseim.maxMessageBytes": DEFAULT_MAX_MESSAGE_BYTES,
    });
    tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "cheeseim-a5a8-")));
    repoRoot = path.join(tmpDir, "repo");
    fs.mkdirSync(path.join(repoRoot, "src"), { recursive: true });
    filePath = path.join(repoRoot, "src", "app.ts");
    fs.writeFileSync(filePath, "line1\nconst x = 1;\nconst y = 2;\nline4\n", "utf8");
    envFilePath = path.join(repoRoot, ".env");
    fs.writeFileSync(envFilePath, "SECRET_KEY=abc\n", "utf8");
    outsideFilePath = path.join(tmpDir, "outside.ts");
    fs.writeFileSync(outsideFilePath, "const outside = true;\n", "utf8");
    symlinkPath = path.join(repoRoot, "src", "escape.ts");
    fs.symlinkSync(outsideFilePath, symlinkPath);

    harness.current!.vscodeModule.workspace.workspaceFolders = [
      { uri: Uri.file(repoRoot), name: "repo", index: 0 },
    ];
  });

  afterEach(() => {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  function setupMockGit(repoOverrides: Partial<MockGitRepo> = {}) {
    const repo: MockGitRepo = {
      rootUri: Uri.file(repoRoot),
      state: {
        HEAD: { commit: COMMIT_C1, name: "main" },
        remotes: [{ name: "origin", fetchUrl: `https://${REPO_KEY}.git` }],
        indexChanges: [],
        workingTreeChanges: [],
        mergeChanges: [],
      },
      show: vi.fn(async (ref: string, rel: string) => {
        if (ref === COMMIT_C1 && rel === "src/app.ts") {
          return "line1\nconst x = 1;\nconst y = 2;\nline4\n";
        }
        throw new Error(`fatal: bad object ${ref}`);
      }),
      log: vi.fn(async () => [
        { hash: COMMIT_C1, message: "feat: initial commit", authorDate: new Date("2026-01-01T00:00:00Z") },
      ]),
      getCommit: vi.fn(async (ref: string) => {
        if (ref === COMMIT_C1) {
          return {
            hash: COMMIT_C1,
            message: "feat: initial commit",
            authorDate: new Date("2026-01-01T00:00:00Z"),
          };
        }
        throw new Error(`fatal: bad object ${ref}`);
      }),
      ...repoOverrides,
    };
    harness.current!.setGitApi({
      repositories: [repo],
      getRepository: () => repo,
    });
    return repo;
  }

  function makePreviewSink(): SharePreviewSink {
    return {
      showPreview: vi.fn(),
      focusChatForConversation: vi.fn(async () => {}),
    };
  }

  // ---------------------------------------------------------------------------
  // A5
  // ---------------------------------------------------------------------------
  it("A5: temporary G2 pick then cancel keeps G1 default and sends 0; timeout keeps G1 bound; absence/dismiss unbinds without fallback", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    setupMockGit();

    const storageKey = buildBindingStorageKey(
      ENDPOINTS.apiBaseUrl,
      ENDPOINTS.wsUrl,
      "user-a",
      REPO_KEY,
    );
    await ctx.globalState.update(BINDINGS_STORAGE_KEY, {
      [storageKey]: {
        repoKey: REPO_KEY,
        displayLabel: REPO_KEY,
        isLocalOnly: false,
        groupIds: ["G1", "G2"],
        defaultGroupId: "G1",
      },
    });

    const { session, sendText, fireGroupDismissed } = createMockSession({
      conversations: [makeGroupConv("G1", "Group 1"), makeGroupConv("G2", "Group 2")],
      groups: [
        { groupId: "G1", groupName: "Group 1" } as GroupRecord,
        { groupId: "G2", groupName: "Group 2" } as GroupRecord,
      ],
    });
    const git = new GitReadOnlyService();
    const projects = new ProjectGroupStore(ctx as any, session, git);
    const share = new ShareController(session, projects, git, makePreviewSink());

    const doc = createMockTextDocument({
      uri: Uri.file(filePath),
      text: "line1\nconst x = 1;\nconst y = 2;\nline4\n",
    });
    h.registerDocument(doc);
    h.vscodeModule.window.activeTextEditor = {
      document: doc,
      selection: new Selection(1, 0, 1, 12),
      selections: [new Selection(1, 0, 1, 12)],
    };

    // 1. Temporary selection of G2 then cancel modal -> 0 sends, G1 remains default.
    h.vscodeModule.window.showQuickPick
      .mockResolvedValueOnce({ label: "仅发送代码片段", include: false })
      .mockImplementationOnce(async (items: Array<{ choice: { targetId: string } }>) =>
        items.find((i) => i.choice.targetId === "G2"),
      );
    h.vscodeModule.window.showInformationMessage.mockResolvedValueOnce(undefined); // cancel
    await share.shareSelectionCommand();
    expect(sendText).toHaveBeenCalledTimes(0);
    expect((await projects.getBindingForActiveContext())?.defaultGroupId).toBe("G1");

    // 2. listGroups timeout -> G1 stays bound (NOT removed), share blocked.
    vi.mocked(session.listJoinedGroups).mockRejectedValue(new Error("timeout"));
    h.vscodeModule.window.showQuickPick
      .mockResolvedValueOnce({ label: "仅发送代码片段", include: false })
      .mockImplementationOnce(async (items: Array<{ choice: { targetId: string } }>) =>
        items.find((i) => i.choice.targetId === "G1"),
      );
    h.vscodeModule.window.showInformationMessage.mockResolvedValueOnce("确认发送");
    await share.shareSelectionCommand();
    expect(sendText).toHaveBeenCalledTimes(0);
    const afterTimeout = await projects.getBindingForActiveContext();
    expect(afterTimeout?.groupIds).toContain("G1");
    expect(afterTimeout?.defaultGroupId).toBe("G1");

    // 3. Authoritative absence -> G1 unbound, defaultGroupId=null (NO silent fallback to G2).
    vi.mocked(session.listJoinedGroups).mockResolvedValue([
      { groupId: "G2", groupName: "Group 2" } as GroupRecord,
    ]);
    const membership = await projects.verifyGroupMembership("G1");
    expect(membership.ok).toBe(false);
    const afterAbsent = await projects.getBindingForActiveContext();
    expect(afterAbsent?.groupIds).toEqual(["G2"]);
    expect(afterAbsent?.defaultGroupId).toBeNull();

    // 4. onGroupDismissed for G2 -> removed cleanly.
    fireGroupDismissed("G2");
    await new Promise((r) => setTimeout(r, 10));
    expect((await projects.getBindingForActiveContext())?.groupIds).toEqual([]);

    share.dispose();
    projects.dispose();
    git.dispose();
  });

  // ---------------------------------------------------------------------------
  // A6
  // ---------------------------------------------------------------------------
  it("A6: doc edit before confirm invalidates preview; whole-file, .env, symlink escape rejected; 16384B ok / 16385B rejected", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    setupMockGit();

    const { session, sendText } = createMockSession({
      conversations: [makeGroupConv("G1", "Group 1")],
      groups: [{ groupId: "G1", groupName: "Group 1" } as GroupRecord],
    });
    const git = new GitReadOnlyService();
    const projects = new ProjectGroupStore(ctx as any, session, git);
    const share = new ShareController(session, projects, git, makePreviewSink());

    const doc = createMockTextDocument({
      uri: Uri.file(filePath),
      text: "line1\nconst x = 1;\nconst y = 2;\nline4\n",
    });
    h.registerDocument(doc);

    // 1. Edit doc while modal is open -> preview invalidated, 0 sends.
    h.vscodeModule.window.activeTextEditor = {
      document: doc,
      selection: new Selection(1, 0, 1, 12),
      selections: [new Selection(1, 0, 1, 12)],
    };
    h.vscodeModule.window.showQuickPick
      .mockResolvedValueOnce({ label: "仅发送代码片段", include: false })
      .mockImplementationOnce(async (items: unknown[]) => items[0]);
    h.vscodeModule.window.showInformationMessage.mockImplementationOnce(async () => {
      doc.setText("line1\nconst x = 999;\nconst y = 2;\nline4\n");
      h.fireTextDocumentChange(doc);
      return "确认发送";
    });
    await share.shareSelectionCommand();
    expect(sendText).toHaveBeenCalledTimes(0);

    // 2. Whole-file selection rejected.
    h.vscodeModule.window.activeTextEditor = {
      document: doc,
      selection: new Selection(0, 0, doc.lineCount - 1, doc.lineAt(doc.lineCount - 1).text.length),
      selections: [new Selection(0, 0, doc.lineCount - 1, doc.lineAt(doc.lineCount - 1).text.length)],
    };
    await share.shareSelectionCommand();
    expect(sendText).toHaveBeenCalledTimes(0);

    // 3. .env sensitive file rejected.
    const envDoc = createMockTextDocument({
      uri: Uri.file(envFilePath),
      text: "FOO=1\nBAR=2\n",
    });
    h.vscodeModule.window.activeTextEditor = {
      document: envDoc,
      selection: new Selection(0, 0, 0, 5),
      selections: [new Selection(0, 0, 0, 5)],
    };
    await share.shareSelectionCommand();
    expect(sendText).toHaveBeenCalledTimes(0);

    // 4. Symlink escaping trusted workspace rejected.
    const symDoc = createMockTextDocument({
      uri: Uri.file(symlinkPath),
      text: "const outside = true;\nline2\n",
    });
    h.vscodeModule.window.activeTextEditor = {
      document: symDoc,
      selection: new Selection(0, 0, 0, 10),
      selections: [new Selection(0, 0, 0, 10)],
    };
    await share.shareSelectionCommand();
    expect(sendText).toHaveBeenCalledTimes(0);

    // 5. 16,384-byte share passes; 16,385-byte share rejected without truncation.
    const overhead = encodeCodeShare({ variant: "snippet", lang: "text", body: "" }).ok
      ? Buffer.byteLength(
          (encodeCodeShare({ variant: "snippet", lang: "text", body: "" }) as { ok: true; text: string }).text,
          "utf8",
        )
      : 0;
    const exactOk = encodeCodeShare(
      { variant: "snippet", lang: "text", body: "a".repeat(16384 - overhead) },
      16384,
    );
    expect(exactOk.ok).toBe(true);
    if (exactOk.ok) expect(exactOk.byteLength).toBe(16384);

    const overByOne = encodeCodeShare(
      { variant: "snippet", lang: "text", body: "a".repeat(16385 - overhead) },
      16384,
    );
    expect(overByOne.ok).toBe(false);
    if (!overByOne.ok) expect(overByOne.code).toBe("EXCEEDS_BYTE_LIMIT");

    share.dispose();
    projects.dispose();
    git.dispose();
  });

  it("A6: spoofed sendText and spoofed locate payloads are rejected before SDK", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();
    const { session, sendText } = createMockSession({
      conversations: [makeGroupConv("G1", "Group 1")],
      messages: {
        "g:G1": [
          {
            localId: "m1",
            serverMsgId: "s1",
            conversationId: "g:G1",
            senderId: "user-b",
            senderName: "Bob",
            seq: 1,
            sendTime: 1000,
            text: "hi",
            deliveryState: "committed",
            revoked: false,
          } as MessageRecord,
        ],
      },
    });
    const git = new GitReadOnlyService();
    const projects = new ProjectGroupStore(ctx as any, session, git);
    const share = new ShareController(session, projects, git, makePreviewSink());
    const locateSpy = vi.spyOn(git, "locateFromMessage");

    const views = new ViewsController({
      extensionUri: ctx.extensionUri as any,
      session,
      projects,
      git,
      share,
      outputChannel: h.vscodeModule.window.createOutputChannel("CheeseIM") as any,
      onManageProjectGroups: async () => {},
      onShareCommit: async () => {},
      onShareLog: async () => {},
    });
    await views.openConversationInView("g:G1", "chat", "Group 1");
    const panel = h.getPanels()[0];
    const binding = (panel.getPostedByType("messages").at(-1)?.binding as number) ?? 1;

    // Spoofed sendText with extra targetConversationId and text.
    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "sendText",
      requestId: "spoof-1",
      epoch: 1,
      binding,
      payload: { draftVersion: 0, targetConversationId: "g:EVIL", text: "injected" },
    });
    // Spoofed locate with extra path/url/command.
    await panel.fireMessage({
      v: PROTOCOL_VERSION,
      type: "locate",
      requestId: "spoof-2",
      epoch: 1,
      binding,
      payload: { localId: "m1", path: "/etc/passwd", url: "file:///etc/passwd", command: "rm" },
    });

    expect(sendText).toHaveBeenCalledTimes(0);
    expect(locateSpy).toHaveBeenCalledTimes(0);
    const errors = panel.getPostedByType("error");
    expect(errors.length).toBeGreaterThanOrEqual(2);

    views.dispose();
    share.dispose();
    projects.dispose();
    git.dispose();
  });

  // ---------------------------------------------------------------------------
  // A7
  // ---------------------------------------------------------------------------
  it("A7: locates C1 in cheeseim-readonly when B is on C2 dirty; missing C1 shows short ID + copy full ID", async () => {
    const h = harness.current!;
    const c1Content = "line1\nconst x = 1;\nconst y = 2;\nline4\n";
    const c2DirtyContent = "// shifted\nline1\nconst x = 999;\n";
    const localDoc = createMockTextDocument({
      uri: Uri.file(filePath),
      text: c2DirtyContent,
      isDirty: true,
    });
    h.registerDocument(localDoc);

    const repo = setupMockGit({
      state: {
        HEAD: { commit: COMMIT_C2, name: "feature" },
        remotes: [{ name: "origin", fetchUrl: `https://${REPO_KEY}.git` }],
        indexChanges: [],
        workingTreeChanges: [{ uri: Uri.file(filePath) }],
        mergeChanges: [],
      },
      show: vi.fn(async (ref: string, rel: string) => {
        if (ref === COMMIT_C1 && rel === "src/app.ts") return c1Content;
        throw new Error(`fatal: bad object ${ref}`);
      }),
    });
    const git = new GitReadOnlyService();

    const encoded = encodeCodeShare({
      variant: "commit",
      lang: "typescript",
      repo: REPO_KEY,
      path: "src/app.ts",
      rev: COMMIT_C1,
      range: { startLine: 2, startCol: 1, endLine: 2, endCol: 13 },
      body: "const x = 1;",
    });
    expect(encoded.ok).toBe(true);

    await git.locateFromMessage({
      localId: "m-c1",
      serverMsgId: "s-c1",
      conversationId: "g:G1",
      senderId: "user-a",
      senderName: "Alice",
      seq: 1,
      sendTime: 1000,
      text: (encoded as { ok: true; text: string }).text,
      deliveryState: "committed",
      revoked: false,
    } as MessageRecord);

    const opened = h.getOpenedEditors();
    expect(opened.length).toBe(1);
    expect(opened[0].document.uri.scheme).toBe(READONLY_SCHEME);
    expect(opened[0].document.getText()).toBe(c1Content);
    expect(opened[0].selection?.start.line).toBe(1);
    expect(opened[0].selection?.start.character).toBe(0);
    // Receiver B's dirty buffer & HEAD remain completely untouched.
    expect(localDoc.getText()).toBe(c2DirtyContent);
    expect(localDoc.isDirty).toBe(true);
    expect(repo.state.HEAD?.commit).toBe(COMMIT_C2);

    // Missing commit C1 -> shows short ID + "本地缺少该版本" + copy full ID, no jump.
    vi.mocked(repo.show).mockRejectedValueOnce(new Error("missing"));
    h.vscodeModule.window.showWarningMessage.mockResolvedValueOnce("复制完整提交 ID");
    await git.locateFromMessage({
      localId: "m-miss",
      serverMsgId: "s-miss",
      conversationId: "g:G1",
      senderId: "user-a",
      senderName: "Alice",
      seq: 2,
      sendTime: 1000,
      text: (encoded as { ok: true; text: string }).text,
      deliveryState: "committed",
      revoked: false,
    } as MessageRecord);

    expect(opened.length).toBe(1); // no new jump!
    expect(h.vscodeModule.window.showWarningMessage).toHaveBeenCalledWith(
      expect.stringContaining("本地缺少该版本"),
      "复制完整提交 ID",
    );
    expect(h.vscodeModule.env.clipboard.writeText).toHaveBeenCalledWith(COMMIT_C1);

    git.dispose();
  });

  // ---------------------------------------------------------------------------
  // A8
  // ---------------------------------------------------------------------------
  it("A8: snapshot with 2 identical matches cancels jump; unique 1 match opens & highlights; commit verifies full hash; revoked rejected", async () => {
    const h = harness.current!;
    setupMockGit();
    const git = new GitReadOnlyService();

    // 1. Two identical matches -> no jump.
    const dupDoc = createMockTextDocument({
      uri: Uri.file(filePath),
      text: "dupLine()\nother\ndupLine()\n",
    });
    h.registerDocument(dupDoc);

    const dupShare = encodeCodeShare({
      variant: "snapshot",
      lang: "typescript",
      repo: REPO_KEY,
      path: "src/app.ts",
      range: { startLine: 1, startCol: 1, endLine: 1, endCol: 10 },
      body: "dupLine()",
    });
    await git.locateFromMessage({
      localId: "m-dup",
      conversationId: "g:G1",
      senderId: "user-a",
      senderName: "Alice",
      seq: 1,
      sendTime: 1000,
      text: (dupShare as { ok: true; text: string }).text,
      deliveryState: "committed",
      revoked: false,
    } as MessageRecord);
    expect(h.getOpenedEditors().length).toBe(0);

    // 2. Unique 1 match -> opens & highlights.
    dupDoc.setText("dupLine()\nconst uniqueVal = 42;\nother\n", false);
    const uniqShare = encodeCodeShare({
      variant: "snapshot",
      lang: "typescript",
      repo: REPO_KEY,
      path: "src/app.ts",
      range: { startLine: 2, startCol: 1, endLine: 2, endCol: 22 },
      body: "const uniqueVal = 42;",
    });
    await git.locateFromMessage({
      localId: "m-uniq",
      conversationId: "g:G1",
      senderId: "user-a",
      senderName: "Alice",
      seq: 2,
      sendTime: 1000,
      text: (uniqShare as { ok: true; text: string }).text,
      deliveryState: "committed",
      revoked: false,
    } as MessageRecord);
    expect(h.getOpenedEditors().length).toBe(1);
    expect(h.getOpenedEditors()[0].selection?.start.line).toBe(1);

    // 3. Commit summary verifies full hash and opens read-only diff document.
    const commitShare = encodeCommitShare({
      repo: REPO_KEY,
      rev: COMMIT_C1,
      subject: "feat: initial commit",
    });
    h.vscodeModule.window.showInformationMessage.mockResolvedValueOnce(undefined);
    await git.locateFromMessage({
      localId: "m-commit",
      conversationId: "g:G1",
      senderId: "user-a",
      senderName: "Alice",
      seq: 3,
      sendTime: 1000,
      text: (commitShare as { ok: true; text: string }).text,
      deliveryState: "committed",
      revoked: false,
    } as MessageRecord);
    const commitEditor = h.getOpenedEditors().at(-1);
    expect(commitEditor?.document.uri.scheme).toBe("cheeseim-readonly");
    expect(commitEditor?.document.uri.path).toBe(`/commit-${COMMIT_C1.slice(0, 7)}.diff`);
    expect(commitEditor?.document.getText()).toContain(COMMIT_C1);
    expect(h.vscodeModule.window.showInformationMessage).toHaveBeenCalledWith(
      expect.stringContaining(COMMIT_C1),
      "复制完整提交 ID",
    );

    // 4. Revoked message -> locate rejected.
    const prevOpened = h.getOpenedEditors().length;
    await git.locateFromMessage({
      localId: "m-revoked",
      conversationId: "g:G1",
      senderId: "user-a",
      senderName: "Alice",
      seq: 4,
      sendTime: 1000,
      text: (uniqShare as { ok: true; text: string }).text,
      deliveryState: "committed",
      revoked: true,
    } as MessageRecord);
    expect(h.getOpenedEditors().length).toBe(prevOpened);
    expect(h.vscodeModule.window.showWarningMessage).toHaveBeenCalledWith(
      expect.stringContaining("已撤回"),
    );

    git.dispose();
  });
});
