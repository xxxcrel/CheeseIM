import { beforeEach, describe, expect, it, vi } from "vitest";
import type { MessageRecord } from "@cheeseim/sdk";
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

import { GitReadOnlyService } from "../../src/host/git";
import { ViewsController } from "../../src/host/views";
import { PROTOCOL_VERSION } from "../../src/shared/events";
import { encodeCommitShare } from "../../src/shared/shareFormat";
import type {
  GitReadOnlyAdapter,
  ProjectGroupService,
  SessionService,
  ShareService,
} from "../../src/host/contracts";

const FULL_SHA = "0123456789abcdef0123456789abcdef01234567";

describe("PR / Issue trusted link cards and missing-commit fallback", () => {
  beforeEach(() => {
    harness.current!.reset({
      "cheeseim.trustedHostingDomains": [
        "github.com",
        "gitlab.com",
        "gitee.com",
      ],
    });
  });

  it("opens trusted external link after confirmation and rejects untrusted/unsafe URIs with 0 calls", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();

    const session: SessionService = {
      getEpoch: () => 1,
      getSnapshot: () => ({
        epoch: 1,
        phase: "connected",
        userId: "u1",
        endpointsConfigured: true,
      }),
      isConnected: () => true,
      getToken: () => "tok",
      getEngine: () => null,
      getConversations: () => [],
      getMessages: () => [],
      ensureStarted: async () => {},
      signInInteractive: async () => true,
      signOutInteractive: async () => {},
      openConversation: async () => [],
      loadOlderMessages: async () => ({
        added: 0,
        hasMore: false,
        reachedLocalLimit: false,
      }),
      sendText: async () => {
        throw new Error("unused");
      },
      sendAttachmentFile: async () => {
        throw new Error("unused");
      },
      fetchAttachmentBytes: async () => {
        throw new Error("unused");
      },
      retryFailedMessage: async () => {
        throw new Error("unused");
      },
      listJoinedGroups: async () => [],
      getRoster: () => ({
        friends: [],
        incomingRequests: [],
        outgoingRequests: [],
        groups: [],
      }),
      refreshRoster: async () => ({
        friends: [],
        incomingRequests: [],
        outgoingRequests: [],
        groups: [],
      }),
      sendFriendRequest: async () => {},
      acceptFriendRequest: async () => {},
      rejectFriendRequest: async () => {},
      cancelFriendRequest: async () => {},
      createGroup: async () => {
        throw new Error("unused");
      },
      ensureDirectConversation: () => null,
      ensureGroupConversation: () => null,
      addFriendInteractive: async () => false,
      createGroupInteractive: async () => null,
      manageFriendRequestsInteractive: async () => {},
      startDirectChatInteractive: async () => null,
      setActiveReadConversation: () => {},
      markReadUpTo: async () => {},
      onStateChange: () => ({ dispose: () => {} }),
      onRosterChange: () => ({ dispose: () => {} }),
      onMessagesChange: () => ({ dispose: () => {} }),
      onGroupDismissed: () => ({ dispose: () => {} }),
      dispose: async () => {},
    };

    const projects: ProjectGroupService = {
      getActiveContext: async () => null,
      getBindingForActiveContext: async () => null,
      manageProjectGroupsCommand: async () => {},
      verifyGroupMembership: async () => ({ ok: true, groupName: "G" }),
      handleGroupDismissed: async () => {},
      onDidChangeBindings: () => ({ dispose: () => {} }),
      dispose: () => {},
    };
    const git: GitReadOnlyAdapter = {
      isGitAvailable: () => true,
      getRepositoryForFile: async () => null,
      locateFromMessage: async () => {},
      listRecentCommits: async () => [],
      dispose: () => {},
    };
    const share: ShareService = {
      shareSelectionCommand: async () => {},
      shareCommitCommand: async () => {},
      shareLogCommand: async () => {},
      cancelPreview: () => {},
      editLogPreview: () => {},
      invalidateAllPreviews: () => {},
      dispose: () => {},
    };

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

    h.vscodeModule.window.registerWebviewViewProvider(
      "cheeseim.conversations",
      views.conversationsProvider as any,
    );
    const view = h.resolveWebviewView("cheeseim.conversations");

    // Trigger ready to inspect sessionStatus binding
    await view.fireMessage({
      v: PROTOCOL_VERSION,
      type: "ready",
      requestId: "r-ready",
      epoch: 0,
      binding: 0,
      payload: { viewKind: "conversations", supportedVersion: PROTOCOL_VERSION },
    });
    const statusMsg = view.getPostedByType("sessionStatus").at(-1) as any;
    expect(statusMsg.payload.trustedHostingDomains).toEqual([
      "github.com",
      "gitlab.com",
      "gitee.com",
    ]);

    const binding = statusMsg.binding as number;

    // Unsafe / untrusted URLs -> rejected with 0 openExternal calls.
    for (const bad of [
      "https://evil.example/a/b/pull/1",
      "javascript:alert(1)",
      "command:workbench.action.terminal.new",
      "https://user:pass@github.com/cheeseim/core/pull/42",
    ]) {
      await view.fireMessage({
        v: PROTOCOL_VERSION,
        type: "openExternalLink",
        requestId: `bad-${bad.slice(0, 8)}`,
        epoch: 1,
        binding,
        payload: { url: bad },
      });
    }
    expect(h.vscodeModule.env.openExternal).not.toHaveBeenCalled();

    // Valid trusted URL -> prompts confirmation and calls openExternal once.
    h.vscodeModule.window.showInformationMessage.mockResolvedValueOnce("打开链接");
    await view.fireMessage({
      v: PROTOCOL_VERSION,
      type: "openExternalLink",
      requestId: "ok-1",
      epoch: 1,
      binding,
      payload: { url: "https://github.com/cheeseim/core/pull/42" },
    });
    expect(h.vscodeModule.env.openExternal).toHaveBeenCalledTimes(1);
    expect((h.vscodeModule.env.openExternal.mock.calls[0][0] as any).toString()).toBe(
      "https://github.com/cheeseim/core/pull/42",
    );

    views.dispose();
  });

  it("offers verified hosting platform URL when commit is missing locally", async () => {
    const h = harness.current!;
    h.vscodeModule.workspace.isTrusted = true;
    h.setGitApi({
      state: "initialized",
      git: { path: "git" },
      repositories: [],
      onDidOpenRepository: () => ({ dispose: () => {} }),
      onDidCloseRepository: () => ({ dispose: () => {} }),
      getRepository: () => null,
    });

    const git = new GitReadOnlyService();
    const encoded = encodeCommitShare({
      repo: "github.com/cheeseim/demo",
      rev: FULL_SHA,
      subject: "feat: demo",
    });
    expect(encoded.ok).toBe(true);
    const msg = {
      localId: "c1",
      conversationId: "g:G1",
      senderId: "u1",
      senderName: "Alice",
      seq: 1,
      sendTime: 1000,
      text: (encoded as { ok: true; text: string }).text,
      deliveryState: "committed",
      revoked: false,
    } as MessageRecord;

    // Cancel -> 0 openExternal calls.
    h.vscodeModule.window.showWarningMessage.mockResolvedValueOnce(undefined);
    await git.locateFromMessage(msg);
    expect(h.vscodeModule.env.openExternal).not.toHaveBeenCalled();

    // Confirm -> opens verified HTTPS commit URL.
    h.vscodeModule.window.showWarningMessage.mockResolvedValueOnce("在托管平台查看");
    await git.locateFromMessage(msg);
    expect(h.vscodeModule.env.openExternal).toHaveBeenCalledTimes(1);
    expect((h.vscodeModule.env.openExternal.mock.calls[0][0] as any).toString()).toBe(
      `https://github.com/cheeseim/demo/commit/${FULL_SHA}`,
    );

    git.dispose();
  });
});
