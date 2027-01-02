import { execFileSync } from "node:child_process";
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { ConversationRecord, MessageRecord } from "@cheeseim/sdk";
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
import { ShareController } from "../../src/host/share";
import { encodeDiffShare, parseShareMessage } from "../../src/shared/shareFormat";
import type {
  ProjectGroupService,
  SessionService,
  SharePreviewSink,
} from "../../src/host/contracts";

function initTempRepo() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "cheeseim-diff-hunk-"));
  const runGit = (...args: string[]) =>
    execFileSync("git", args, { cwd: dir, encoding: "utf8" }).trim();
  runGit("init");
  runGit("config", "user.name", "Test User");
  runGit("config", "user.email", "test@example.com");
  runGit("remote", "add", "origin", "https://github.com/cheeseim/demo.git");

  const filePath = path.join(dir, "app.ts");
  fs.writeFileSync(
    filePath,
    ["line1", "line2", "const value = 1;", "line4", "line5"].join("\n") + "\n",
    "utf8",
  );
  runGit("add", "app.ts");
  runGit("commit", "-m", "init app.ts");
  const hash1 = runGit("rev-parse", "HEAD");

  fs.writeFileSync(
    filePath,
    ["line1", "line2", "const value = 2;", "line4", "line5"].join("\n") + "\n",
    "utf8",
  );
  runGit("add", "app.ts");
  runGit("commit", "-m", "update value to 2");
  const hash2 = runGit("rev-parse", "HEAD");

  return { dir, filePath, hash1, hash2, runGit };
}

function makeMockRepo(
  h: ReturnType<typeof createVscodeHarness>,
  dir: string,
  headHash: string,
) {
  return {
    rootUri: h.vscodeModule.Uri.file(dir),
    inputBox: { value: "" },
    state: {
      HEAD: { type: 0, name: "main", commit: headHash },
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
      message: rev,
      parents: [],
    })),
    log: vi.fn(async () => []),
    show: vi.fn(async (rev: string, relPath: string) =>
      execFileSync("git", ["show", `${rev}:${relPath}`], {
        cwd: dir,
        encoding: "utf8",
      }),
    ),
  };
}

describe("Single-file single-hunk Git Diff sharing", () => {
  beforeEach(() => {
    harness.current!.reset();
  });

  it("previews and sends a single working-tree diff hunk once on confirm, and sends 0 on cancel", async () => {
    const h = harness.current!;
    const { dir, filePath, hash2 } = initTempRepo();
    try {
      // Modify working tree without committing.
      fs.writeFileSync(
        filePath,
        ["line1", "line2", "const value = 99;", "line4", "line5"].join("\n") + "\n",
        "utf8",
      );

      h.vscodeModule.workspace.isTrusted = true;
      h.vscodeModule.workspace.workspaceFolders = [
        { uri: h.vscodeModule.Uri.file(dir), name: "demo", index: 0 },
      ];
      h.vscodeModule.window.activeTextEditor = {
        document: {
          uri: h.vscodeModule.Uri.file(filePath),
          isUntitled: false,
          isDirty: false,
          version: 1,
          lineCount: 6,
          languageId: "typescript",
          getText: () => "",
        },
        selection: new h.vscodeModule.Selection(2, 0, 2, 0),
        selections: [new h.vscodeModule.Selection(2, 0, 2, 0)],
      } as any;

      const repo = makeMockRepo(h, dir, hash2);
      h.setGitApi({
        state: "initialized",
        git: { path: "git" },
        repositories: [repo],
        onDidOpenRepository: () => ({ dispose: () => {} }),
        onDidCloseRepository: () => ({ dispose: () => {} }),
        getRepository: () => repo,
      });

      const git = new GitReadOnlyService();
      const sent: Array<{ convId: string; text: string }> = [];
      const conv: ConversationRecord = {
        conversationId: "g:G1",
        conversationType: 2,
        targetId: "G1",
        kind: "group",
        title: "研发群",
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
        getConversations: () => [conv],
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
        sendText: async (convId, text) => {
          sent.push({ convId, text });
          return {
            localId: "m1",
            conversationId: convId,
            senderId: "u1",
            senderName: "Alice",
            seq: 1,
            sendTime: 1000,
            text,
            deliveryState: "committed",
            revoked: false,
          } as MessageRecord;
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
        listJoinedGroups: async () => [{ groupId: "G1", groupName: "研发群" }],
        getRoster: () => ({
          friends: [],
          incomingRequests: [],
          outgoingRequests: [],
          groups: [{ groupId: "G1", groupName: "研发群" }],
        }),
        refreshRoster: async () => ({
          friends: [],
          incomingRequests: [],
          outgoingRequests: [],
          groups: [{ groupId: "G1", groupName: "研发群" }],
        }),
        sendFriendRequest: async () => {},
        acceptFriendRequest: async () => {},
        rejectFriendRequest: async () => {},
        cancelFriendRequest: async () => {},
        createGroup: async () => {
          throw new Error("unused");
        },
        ensureDirectConversation: () => null,
        ensureGroupConversation: () => conv,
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
        getActiveContext: async () => ({
          repoRootPath: dir,
          repoKey: "github.com/cheeseim/demo",
          displayLabel: "github.com/cheeseim/demo",
          isLocalOnly: false,
          binding: {
            repoKey: "github.com/cheeseim/demo",
            displayLabel: "github.com/cheeseim/demo",
            isLocalOnly: false,
            groupIds: ["G1"],
            defaultGroupId: "G1",
          },
        }),
        getBindingForActiveContext: async () => ({
          repoKey: "github.com/cheeseim/demo",
          displayLabel: "github.com/cheeseim/demo",
          isLocalOnly: false,
          groupIds: ["G1"],
          defaultGroupId: "G1",
        }),
        manageProjectGroupsCommand: async () => {},
        verifyGroupMembership: async () => ({
          ok: true,
          groupName: "研发群",
        }),
        handleGroupDismissed: async () => {},
        onDidChangeBindings: () => ({ dispose: () => {} }),
        dispose: () => {},
      };

      const previews: Array<unknown> = [];
      const sink: SharePreviewSink = {
        showPreview: (p) => previews.push(p),
        focusChatForConversation: async () => {},
      };

      const share = new ShareController(session, projects, git, sink);

      // First run: cancel at confirm dialog -> 0 send.
      h.vscodeModule.window.showQuickPick
        .mockResolvedValueOnce({ label: "工作树改动", source: "working" })
        .mockResolvedValueOnce({ label: "附带仓库标识", include: true })
        .mockResolvedValueOnce({
          label: "研发群",
          choice: {
            conversationId: "g:G1",
            kind: "group",
            name: "研发群",
            targetId: "G1",
          },
        });
      h.vscodeModule.window.showInformationMessage.mockResolvedValueOnce(undefined);
      await share.shareDiffHunkCommand("g:G1");
      expect(sent).toHaveLength(0);
      expect(previews.some((p) => p !== null)).toBe(true);

      // Second run: confirm -> sends exactly 1 Diff v1 message.
      h.vscodeModule.window.showQuickPick
        .mockResolvedValueOnce({ label: "工作树改动", source: "working" })
        .mockResolvedValueOnce({ label: "附带仓库标识", include: true })
        .mockResolvedValueOnce({
          label: "研发群",
          choice: {
            conversationId: "g:G1",
            kind: "group",
            name: "研发群",
            targetId: "G1",
          },
        });
      h.vscodeModule.window.showInformationMessage.mockResolvedValueOnce("确认发送");
      await share.shareDiffHunkCommand("g:G1");

      expect(sent).toHaveLength(1);
      const parsed = parseShareMessage(sent[0].text);
      expect(parsed?.kind).toBe("diff");
      if (parsed?.kind === "diff") {
        expect(parsed.source).toBe("working");
        expect(parsed.oldPath).toBe("app.ts");
        expect(parsed.body).toContain("-const value = 2;");
        expect(parsed.body).toContain("+const value = 99;");
      }

      share.dispose();
      git.dispose();
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  it("opens native readonly vscode.diff with selection for commits diff, and readonly patch fallback for missing commit or working tree", async () => {
    const h = harness.current!;
    const { dir, hash1, hash2 } = initTempRepo();
    try {
      h.vscodeModule.workspace.isTrusted = true;
      h.vscodeModule.workspace.workspaceFolders = [
        { uri: h.vscodeModule.Uri.file(dir), name: "demo", index: 0 },
      ];
      const repo = makeMockRepo(h, dir, hash2);
      h.setGitApi({
        state: "initialized",
        git: { path: "git" },
        repositories: [repo],
        onDidOpenRepository: () => ({ dispose: () => {} }),
        onDidCloseRepository: () => ({ dispose: () => {} }),
        getRepository: () => repo,
      });

      const git = new GitReadOnlyService();

      // 1) Both commits exist locally -> vscode.diff with selection.
      const commitDiff = encodeDiffShare({
        source: "commits",
        repo: "github.com/cheeseim/demo",
        oldPath: "app.ts",
        newPath: "app.ts",
        baseRev: hash1,
        headRev: hash2,
        oldStart: 1,
        oldLines: 5,
        newStart: 1,
        newLines: 5,
        body: " line1\n line2\n-const value = 1;\n+const value = 2;\n line4\n line5",
      });
      expect(commitDiff.ok).toBe(true);
      await git.locateFromMessage({
        localId: "d1",
        conversationId: "g:G1",
        senderId: "u1",
        senderName: "Alice",
        seq: 1,
        sendTime: 1000,
        text: (commitDiff as { ok: true; text: string }).text,
        deliveryState: "committed",
        revoked: false,
      } as MessageRecord);

      const diffCall = h.vscodeModule.commands.executeCommand.mock.calls.find(
        (c: unknown[]) => c[0] === "vscode.diff",
      );
      expect(diffCall).toBeTruthy();
      expect((diffCall![1] as any).scheme).toBe("cheeseim-readonly");
      expect((diffCall![2] as any).scheme).toBe("cheeseim-readonly");
      expect((diffCall![4] as any)?.selection).toBeTruthy();

      // 2) Missing commit hash -> safe readonly patch fallback (no working tree modification).
      const missingHash = "deadbeef".repeat(5);
      const missingDiff = encodeDiffShare({
        source: "commits",
        repo: "github.com/cheeseim/demo",
        oldPath: "app.ts",
        newPath: "app.ts",
        baseRev: missingHash,
        headRev: hash2,
        oldStart: 1,
        oldLines: 2,
        newStart: 1,
        newLines: 2,
        body: "-a\n+b",
      });
      expect(missingDiff.ok).toBe(true);
      await git.locateFromMessage({
        localId: "d2",
        conversationId: "g:G1",
        senderId: "u1",
        senderName: "Alice",
        seq: 2,
        sendTime: 2000,
        text: (missingDiff as { ok: true; text: string }).text,
        deliveryState: "committed",
        revoked: false,
      } as MessageRecord);

      expect(h.vscodeModule.window.showTextDocument).toHaveBeenCalled();

      git.dispose();
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });
});
