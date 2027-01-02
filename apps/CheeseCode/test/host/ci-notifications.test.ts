import { beforeEach, describe, expect, it } from "vitest";
import { createVscodeHarness } from "./vscodeMock";

const { harness } = vi.hoisted(() => ({
  harness: { current: null as ReturnType<typeof createVscodeHarness> | null },
}));

import { vi } from "vitest";

vi.mock("vscode", async () => {
  const mod = await import("./vscodeMock");
  const created = mod.createVscodeHarness();
  harness.current = created;
  return created.vscodeModule;
});

import { ViewsController } from "../../src/host/views";
import { PROTOCOL_VERSION } from "../../src/shared/events";
import type {
  GitReadOnlyAdapter,
  ProjectGroupService,
  SessionService,
  ShareService,
} from "../../src/host/contracts";

describe("CI notifications host integration", () => {
  beforeEach(() => {
    harness.current!.reset({
      "cheeseim.trustedHostingDomains": ["github.com", "gitlab.com", "gitee.com"],
      "cheeseim.trustedBotUserIds": ["bot-ci"],
    });
  });

  it("pushes trustedBotUserIds in sessionStatus and validates CI run URLs before openExternal", async () => {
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

    await view.fireMessage({
      v: PROTOCOL_VERSION,
      type: "ready",
      requestId: "ci-ready",
      epoch: 0,
      binding: 0,
      payload: { viewKind: "conversations", supportedVersion: PROTOCOL_VERSION },
    });

    const statusMsg = view.getPostedByType("sessionStatus").at(-1) as any;
    expect(statusMsg.payload.trustedBotUserIds).toEqual(["bot-ci"]);

    const binding = statusMsg.binding as number;

    // Untrusted CI URL -> rejected, 0 calls.
    await view.fireMessage({
      v: PROTOCOL_VERSION,
      type: "openExternalLink",
      requestId: "ci-bad",
      epoch: 1,
      binding,
      payload: { url: "https://evil.example/team/order/actions/runs/81" },
    });
    expect(h.vscodeModule.env.openExternal).not.toHaveBeenCalled();

    // Trusted GitHub Actions run URL -> confirmed and opened once.
    h.vscodeModule.window.showInformationMessage.mockResolvedValueOnce("打开链接");
    await view.fireMessage({
      v: PROTOCOL_VERSION,
      type: "openExternalLink",
      requestId: "ci-ok",
      epoch: 1,
      binding,
      payload: { url: "https://github.com/team/order/actions/runs/81" },
    });
    expect(h.vscodeModule.env.openExternal).toHaveBeenCalledTimes(1);
    expect((h.vscodeModule.env.openExternal.mock.calls[0][0] as any).toString()).toBe(
      "https://github.com/team/order/actions/runs/81",
    );

    // Trusted GitHub Release URL (from Bot Card action) -> confirmed and opened.
    h.vscodeModule.window.showInformationMessage.mockResolvedValueOnce("打开链接");
    await view.fireMessage({
      v: PROTOCOL_VERSION,
      type: "openExternalLink",
      requestId: "rel-ok",
      epoch: 1,
      binding,
      payload: {
        url: "https://github.com/cheeseocean/CheeseIM/releases/tag/cheesecode-v0.6.0",
      },
    });
    expect(h.vscodeModule.env.openExternal).toHaveBeenCalledTimes(2);

    // manageTrustedBot add & remove updates Global config and pushes sessionStatus.
    await view.fireMessage({
      v: PROTOCOL_VERSION,
      type: "manageTrustedBot",
      requestId: "bot-add",
      epoch: 1,
      binding,
      payload: { action: "add", botUserId: "release_bot" },
    });
    let latestStatus = view.getPostedByType("sessionStatus").at(-1) as any;
    expect(latestStatus.payload.trustedBotUserIds).toEqual([
      "bot-ci",
      "release_bot",
    ]);

    await view.fireMessage({
      v: PROTOCOL_VERSION,
      type: "manageTrustedBot",
      requestId: "bot-rm",
      epoch: 1,
      binding,
      payload: { action: "remove", botUserId: "bot-ci" },
    });
    latestStatus = view.getPostedByType("sessionStatus").at(-1) as any;
    expect(latestStatus.payload.trustedBotUserIds).toEqual(["release_bot"]);

    views.dispose();
  });
});
