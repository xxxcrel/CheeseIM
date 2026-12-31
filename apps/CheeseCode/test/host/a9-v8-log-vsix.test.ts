import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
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

import { activate, deactivate } from "../../src/extension";
import { ShareController } from "../../src/host/share";
import { ProjectGroupStore } from "../../src/host/projects";
import { GitReadOnlyService } from "../../src/host/git";
import type { SessionService, SharePreviewSink } from "../../src/host/contracts";
import type { SharePreviewProjection } from "../../src/shared/events";
import {
  ALLOWLIST_REGEX,
  inspectVsixArchive,
  packageVsix,
  verifyVsixArchive,
} from "../../scripts/package-vsix.mjs";

const PKG_DIR = path.resolve(__dirname, "..", "..");

describe("A9 + V2 + V8 Host Integration: Log Redaction, Untrusted/No-Git, VSIX Packaging", () => {
  let tmpDir: string;

  beforeEach(() => {
    harness.current!.reset();
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "cheeseim-a9v8-"));
  });

  afterEach(async () => {
    await deactivate();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  // ---------------------------------------------------------------------------
  // A9
  // ---------------------------------------------------------------------------
  it("A9: private key refused; secrets redacted & re-scanned on edit; zero secret leaks; clipboard read once", async () => {
    const h = harness.current!;
    const ctx = h.createExtensionContext();

    const fakeJwt =
      "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJ1c2VyLTEyMyIsIm5hbWUiOiJUZXN0VXNlciJ9.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c";
    const fakeBearer = "SUPER_SECRET_BEARER_TOKEN_987654321";
    const fakeCookie = "sid=SUPER_SECRET_COOKIE_VALUE_XYZ";
    const fakeHomePath = "/home/secretuser/private/app.log";

    const sendText = vi.fn(async (convId: string, text: string) => ({
      localId: "l1",
      serverMsgId: "s1",
      conversationId: convId,
      senderId: "user-a",
      senderName: "Alice",
      seq: 1,
      sendTime: 1000,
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
        endpoints: { apiBaseUrl: "http://127.0.0.1:18079", wsUrl: "ws://127.0.0.1:5147/ws" },
        endpointsConfigured: true,
      }),
      isConnected: () => true,
      getToken: () => "tok",
      getEngine: () => null,
      getConversations: () => [
        {
          conversationId: "g:logs",
          conversationType: 2,
          targetId: "logs",
          kind: "group",
          title: "Logs",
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
        } as ConversationRecord,
      ],
      getMessages: () => [],
      ensureStarted: vi.fn(async () => {}),
      signInInteractive: vi.fn(async () => true),
      signOutInteractive: vi.fn(async () => {}),
      openConversation: vi.fn(async () => []),
      loadOlderMessages: vi.fn(async () => ({ added: 0, hasMore: false, reachedLocalLimit: false })),
      sendText,
      retryFailedMessage: vi.fn(),
      listJoinedGroups: vi.fn(async () => [{ groupId: "logs", groupName: "Logs" } as any]),
      ensureGroupConversation: vi.fn(() => null),
      setActiveReadConversation: vi.fn(),
      markReadUpTo: vi.fn(async () => {}),
      onStateChange: () => ({ dispose: () => {} }),
      onMessagesChange: () => ({ dispose: () => {} }),
      onGroupDismissed: () => ({ dispose: () => {} }),
      dispose: vi.fn(async () => {}),
    };

    const capturedPreviews: Array<SharePreviewProjection | null> = [];
    const sink: SharePreviewSink = {
      showPreview: (p) => capturedPreviews.push(p),
      focusChatForConversation: vi.fn(async () => {}),
    };

    const git = new GitReadOnlyService();
    const projects = new ProjectGroupStore(ctx as any, session, git);
    const share = new ShareController(session, projects, git, sink);

    // 1. Private key block refused with 0 sends.
    h.setClipboardText(
      "ERROR boot failed\n-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEA\n-----END RSA PRIVATE KEY-----\n",
    );
    h.vscodeModule.window.showQuickPick.mockResolvedValueOnce({ id: "clipboard", label: "clipboard" });
    await share.shareLogCommand();
    expect(sendText).toHaveBeenCalledTimes(0);
    expect(h.getClipboardReadCount()).toBe(1);

    // 2. Non-private-key log redacted, edited via editLogPreview (re-scanned), then confirmed.
    h.setClipboardText(
      [
        `ERROR token=${fakeJwt}`,
        `Authorization: Bearer ${fakeBearer}`,
        `Cookie: ${fakeCookie}`,
        `at ${fakeHomePath}:42:7`,
      ].join("\n"),
    );
    h.vscodeModule.window.showQuickPick
      .mockResolvedValueOnce({ id: "clipboard", label: "clipboard" })
      .mockImplementationOnce(async (items: unknown[]) => items[0]);

    let previewId = "";
    h.vscodeModule.window.showInformationMessage.mockImplementationOnce(async () => {
      const latest = capturedPreviews.filter(Boolean).at(-1);
      previewId = latest?.previewId ?? "";
      // User edits preview text re-introducing a secret -> must be re-scanned & redacted!
      share.editLogPreview(previewId, `INFO ok\nAuthorization: Bearer ${fakeBearer}\n`);
      return "确认发送";
    });

    await share.shareLogCommand();

    // Clipboard read count incremented by exactly 1 for this command invocation (total 2 across 2 calls).
    expect(h.getClipboardReadCount()).toBe(2);

    const allPreviewText = capturedPreviews
      .filter((p): p is SharePreviewProjection => p !== null)
      .map((p) => p.finalText)
      .join("\n");
    const allOutputText = h.getAllOutputText();
    const allSentText = sendText.mock.calls.map((c) => c[1]).join("\n");

    for (const secret of [fakeJwt, fakeBearer, fakeCookie, "/home/secretuser/"]) {
      expect(allPreviewText).not.toContain(secret);
      expect(allSentText).not.toContain(secret);
      expect(allOutputText).not.toContain(secret);
    }

    share.dispose();
    projects.dispose();
    git.dispose();
  });

  // ---------------------------------------------------------------------------
  // V2: Untrusted & No-Git
  // ---------------------------------------------------------------------------
  it("V2: activates cleanly with isTrusted=false and vscode.git absent; never calls setKeysForSync", async () => {
    const h = harness.current!;
    h.setWorkspaceTrusted(false);
    h.setGitApi(undefined);

    const ctx = h.createExtensionContext();
    const services = activate(ctx as any);

    expect(services.git.isGitAvailable()).toBe(false);
    expect(h.setKeysForSyncSpy).not.toHaveBeenCalled();

    // Untrusted share & project commands blocked cleanly with warning messages.
    await h.vscodeModule.commands.executeCommand("cheeseim.manageProjectGroups");
    await h.vscodeModule.commands.executeCommand("cheeseim.shareSelection");
    await h.vscodeModule.commands.executeCommand("cheeseim.shareCommit");
    await h.vscodeModule.commands.executeCommand("cheeseim.shareLog");

    expect(h.vscodeModule.window.showWarningMessage).toHaveBeenCalledTimes(4);
    expect(h.vscodeModule.window.showErrorMessage).not.toHaveBeenCalled();
  });

  // ---------------------------------------------------------------------------
  // V8: VSIX Packaging & Strict Allowlist Audit
  // ---------------------------------------------------------------------------
  it("V8: packageVsix builds valid OPC VSIX passing strict allowlist & zero forbidden entries", () => {
    const repoDist = path.join(PKG_DIR, "dist");
    const hasRepoDist =
      fs.existsSync(path.join(repoDist, "host", "extension.cjs")) &&
      fs.existsSync(path.join(repoDist, "webview", "assets", "webview.js")) &&
      fs.existsSync(path.join(repoDist, "webview", "assets", "webview.css"));

    const distDir = hasRepoDist ? repoDist : path.join(tmpDir, "dist");
    if (!hasRepoDist) {
      fs.mkdirSync(path.join(distDir, "host"), { recursive: true });
      fs.mkdirSync(path.join(distDir, "webview", "assets"), { recursive: true });
      fs.writeFileSync(
        path.join(distDir, "host", "extension.cjs"),
        '"use strict";module.exports={activate(){},deactivate(){}};',
        "utf8",
      );
      fs.writeFileSync(
        path.join(distDir, "webview", "assets", "webview.js"),
        "console.log('cheeseim webview');",
        "utf8",
      );
      fs.writeFileSync(
        path.join(distDir, "webview", "assets", "webview.css"),
        "body{margin:0;}",
        "utf8",
      );
    }

    const vsixOut = path.join(tmpDir, "cheeseim-vscode-test.vsix");
    const result = packageVsix({
      pkgDir: PKG_DIR,
      distDir,
      out: vsixOut,
      silent: true,
    });

    expect(fs.existsSync(vsixOut)).toBe(true);
    expect(result.totalSize).toBeGreaterThan(0);

    const inspected = inspectVsixArchive(vsixOut);
    const verified = verifyVsixArchive(vsixOut);
    expect(verified.entries.length).toBe(inspected.entries.length);

    for (const entry of inspected.entries) {
      expect(ALLOWLIST_REGEX.test(entry.name)).toBe(true);
      expect(entry.name).not.toMatch(/\.map$/);
      expect(entry.name).not.toMatch(/^extension\/(src|test|scripts|node_modules)\//);
      expect(entry.name).not.toMatch(/\.env/);
      expect(entry.name).not.toMatch(/\.vscode\//);
    }

    const names = new Set(inspected.entries.map((e) => e.name));
    expect(names.has("[Content_Types].xml")).toBe(true);
    expect(names.has("extension.vsixmanifest")).toBe(true);
    expect(names.has("extension/package.json")).toBe(true);
    expect(names.has("extension/media/activity-bar.svg")).toBe(true);
    expect(names.has("extension/media/icon.png")).toBe(true);
    expect(names.has("extension/dist/host/extension.cjs")).toBe(true);
    expect(names.has("extension/dist/webview/assets/webview.js")).toBe(true);
    expect(names.has("extension/dist/webview/assets/webview.css")).toBe(true);

    const manifest = inspected.entries
      .find((e) => e.name === "extension.vsixmanifest")!
      .data.toString("utf8");
    expect(manifest).toContain('PackageManifest Version="2.0.0"');
    expect(manifest).toContain('Publisher="cheeseim"');
    expect(manifest).toContain('Id="cheeseim-vscode"');
    expect(manifest).toContain("<Icon>extension/media/icon.png</Icon>");
    expect(manifest).toContain('Path="extension/media/icon.png"');
  });
});
