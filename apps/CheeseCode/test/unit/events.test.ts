import { describe, expect, it } from "vitest";
import { WebviewBridge } from "../../src/webview/vscodeApi";
import {
  MAX_DRAFT_CHARS,
  MAX_EVENT_PAYLOAD_BYTES,
  PROTOCOL_VERSION,
  parseHostToWebviewMessage,
  parseWebviewToHostMessage,
} from "../../src/shared/events";

describe("events protocol v1", () => {
  const baseEnv = {
    v: PROTOCOL_VERSION,
    requestId: "r1",
    epoch: 1,
    binding: 2,
  };

  describe("parseWebviewToHostMessage valid messages", () => {
    it("accepts every valid message type", () => {
      const validMessages = [
        {
          ...baseEnv,
          type: "ready",
          payload: { viewKind: "chat", supportedVersion: 1 },
        },
        {
          ...baseEnv,
          type: "open",
          payload: { conversationId: "g_1001" },
        },
        {
          ...baseEnv,
          type: "openDirect",
          payload: { targetUserId: "u2", title: "Bob" },
        },
        {
          ...baseEnv,
          type: "openGroup",
          payload: { groupId: "g100", groupName: "研发群" },
        },
        {
          ...baseEnv,
          type: "friendRequestAction",
          payload: { action: "accept", friendUserId: "u2" },
        },
        {
          ...baseEnv,
          type: "friendRequestAction",
          payload: { action: "reject", friendUserId: "u3" },
        },
        {
          ...baseEnv,
          type: "friendRequestAction",
          payload: { action: "cancel", friendUserId: "u4" },
        },
        {
          ...baseEnv,
          type: "older",
          payload: { earliestSeq: 42 },
        },
        {
          ...baseEnv,
          type: "draft",
          payload: { draftVersion: 3, text: "hello world" },
        },
        {
          ...baseEnv,
          type: "sendText",
          payload: { draftVersion: 12 },
        },
        {
          ...baseEnv,
          type: "retry",
          payload: { clientMsgId: "cid-123" },
        },
        {
          ...baseEnv,
          type: "focus",
          payload: { focused: true },
        },
        {
          ...baseEnv,
          type: "atBottom",
          payload: { atBottom: true, renderedMaxSeq: 88, revision: 9 },
        },
        {
          ...baseEnv,
          type: "cancelPreview",
          payload: { previewId: "prev-1" },
        },
        {
          ...baseEnv,
          type: "locate",
          payload: { localId: "loc-1", serverMsgId: "srv-9" },
        },
        {
          ...baseEnv,
          type: "locate",
          payload: { localId: "loc-2" },
        },
        {
          ...baseEnv,
          type: "loadAttachmentMedia",
          payload: { localId: "loc-att-1", serverMsgId: "srv-att-1", variant: "thumbnail" },
        },
        {
          ...baseEnv,
          type: "downloadAttachment",
          payload: { localId: "loc-att-1" },
        },
        {
          ...baseEnv,
          type: "uiAction",
          payload: { action: "sendAttachment" },
        },
        {
          ...baseEnv,
          type: "uiAction",
          payload: { action: "openSideChat" },
        },
        {
          ...baseEnv,
          type: "uiAction",
          payload: { action: "addFriend" },
        },
        {
          ...baseEnv,
          type: "uiAction",
          payload: { action: "createGroup" },
        },
        {
          ...baseEnv,
          type: "uiAction",
          payload: { action: "refreshRoster" },
        },
        {
          ...baseEnv,
          type: "uiAction",
          payload: { action: "shareDiff" },
        },
        {
          ...baseEnv,
          type: "openExternalLink",
          payload: { url: "https://github.com/cheeseim/core/pull/42" },
        },
        {
          ...baseEnv,
          type: "manageTrustedBot",
          payload: { action: "add", botUserId: "ci_bot" },
        },
        {
          ...baseEnv,
          type: "openFileLink",
          payload: { path: "src/index.ts", line: 12, endLine: 18 },
        },
        {
          ...baseEnv,
          type: "reviewAgentChanges",
          payload: { paths: ["src/a.ts", "src/b.ts"] },
        },
        {
          ...baseEnv,
          type: "updateAgentThread",
          payload: { conversationId: "g:t1", activeAgentId: "agy", permissionMode: "ask", useWorktree: true },
        },
        {
          ...baseEnv,
          type: "resetAgentThread",
          payload: { conversationId: "g:t1" },
        },
        {
          ...baseEnv,
          type: "resolveAgentPermission",
          payload: { nonce: "n_1", decision: "once" },
        },
        {
          ...baseEnv,
          type: "threadWorktreeAction",
          payload: { conversationId: "g:t1", action: "merge" },
        },
        {
          ...baseEnv,
          type: "logPreviewEdit",
          payload: { previewId: "prev-2", editedText: "trimmed log line" },
        },
        {
          ...baseEnv,
          type: "loadConversationDetail",
          payload: {},
        },
        {
          ...baseEnv,
          type: "updateConversationPref",
          payload: { pinned: true, recvMsgOpt: 1 },
        },
        {
          ...baseEnv,
          type: "conversationAction",
          payload: { action: "toggleProjectBind" },
        },
        {
          ...baseEnv,
          type: "groupMemberAction",
          payload: { action: "setAdmin", userId: "u2" },
        },
      ];

      for (const msg of validMessages) {
        const res = parseWebviewToHostMessage(msg);
        expect(res.ok, `expected valid for ${msg.type}`).toBe(true);
      }
    });
  });

  it("routes chat and settings actions with the active account epoch and panel binding", () => {
    const posted: unknown[] = [];
    const bridge = new WebviewBridge({ postMessage: message => posted.push(message) });
    const settings = {
      sendKey: "mod+enter",
      density: "compact",
      receiveOpt: 1,
      devices: [],
      diagnostics: [{ label: "连接状态", value: "已连接" }],
      loading: false,
    };
    expect(bridge.handleRawMessage({
      v: PROTOCOL_VERSION, epoch: 3, binding: 4, revision: 1,
      type: "settingsState", payload: settings,
    })).not.toBeNull();
    bridge.sendText(2, { serverMsgId: "s1", preview: "原文" });
    bridge.copyText("原文");
    bridge.revokeMessage("g:42", "s1");
    bridge.loadSettingsState();
    bridge.updateProfile({ nickname: "奶酪" });
    bridge.updateSettings({ sendKey: "mod+enter", density: "compact", receiveOpt: 1 });
    bridge.deviceAction("kickoff", "other-device");
    bridge.uiAction("reconnect");
    expect(posted).toHaveLength(8);
    for (const message of posted) {
      expect(message).toMatchObject({ epoch: 3, binding: 4 });
      expect(parseWebviewToHostMessage(message).ok).toBe(true);
    }
    expect(bridge.handleRawMessage({
      v: PROTOCOL_VERSION, epoch: 2, binding: 4, revision: 9,
      type: "settingsState", payload: settings,
    })).toBeNull();
  });

  it.each([
    ["deviceAction", { action: "kickoff" }],
    ["deviceAction", { action: "kickoffAll", deviceId: "single-device" }],
    ["sendText", { draftVersion: 1, replyTo: { serverMsgId: "", preview: "" } }],
    ["updateSettings", { density: "invalid" }],
    ["updateSettings", { receiveOpt: 3 }],
  ])("rejects invalid %s parameters", (type, payload) => {
    expect(parseWebviewToHostMessage({ ...baseEnv, type, payload }).ok).toBe(false);
  });

  describe("parseWebviewToHostMessage rejects invalid/spoofed inputs", () => {
    it("rejects confirmSend event type", () => {
      const res = parseWebviewToHostMessage({
        ...baseEnv,
        type: "confirmSend",
        payload: { previewId: "p1" },
      });
      expect(res.ok).toBe(false);
    });

    it("rejects invalid friendRequestAction and extra keys on openDirect/openGroup", () => {
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "friendRequestAction",
          payload: { action: "deleteAll", friendUserId: "u2" },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "openDirect",
          payload: { targetUserId: "u2", extra: "bad" },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "openGroup",
          payload: { groupId: "", groupName: "bad" },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "loadAttachmentMedia",
          payload: { localId: "l1", url: "https://evil.example/a.png" },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "downloadAttachment",
          payload: { localId: "l1", attachmentId: "spoofed" },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "loadConversationDetail",
          payload: { conversationId: "g:spoofed" },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "updateConversationPref",
          payload: { recvMsgOpt: 9 },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "conversationAction",
          payload: { action: "dropDatabase" },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "groupMemberAction",
          payload: { action: "mute", userId: "" },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "openExternalLink",
          payload: { url: "https://github.com/a/b/pull/1", extra: true },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "manageTrustedBot",
          payload: { action: "reset", botUserId: "ci_bot" },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "openFileLink",
          payload: { path: "", line: 1 },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "openFileLink",
          payload: { path: "src/a.ts", line: 0 },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "reviewAgentChanges",
          payload: { paths: [] },
        }).ok,
      ).toBe(false);
    });

    it("rejects spoofed targetConversationId or text on sendText", () => {
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "sendText",
          payload: { draftVersion: 1, targetConversationId: "g_evil" },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "sendText",
          payload: { draftVersion: 1, text: "injected" },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "sendText",
          payload: { draftVersion: 1, conversationId: "g_evil" },
        }).ok,
      ).toBe(false);
    });

    it("rejects path, url, command, rev, or text on locate", () => {
      for (const extra of [
        { path: "/etc/passwd" },
        { url: "https://evil.example" },
        { command: "workbench.action.terminal.new" },
        { rev: "HEAD~1" },
        { text: "fake code" },
      ]) {
        const res = parseWebviewToHostMessage({
          ...baseEnv,
          type: "locate",
          payload: { localId: "l1", ...extra },
        });
        expect(res.ok).toBe(false);
      }
    });

    it("rejects extra envelope keys and protocol version mismatch", () => {
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "focus",
          payload: { focused: true },
          extra: true,
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          v: 2,
          type: "focus",
          payload: { focused: true },
        }).ok,
      ).toBe(false);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "ready",
          payload: { viewKind: "chat", supportedVersion: 2 },
        }).ok,
      ).toBe(false);
    });

    it("rejects non-safe integers and negative values", () => {
      for (const bad of [-1, 1.5, NaN, Infinity, Number.MAX_SAFE_INTEGER + 1]) {
        expect(
          parseWebviewToHostMessage({
            ...baseEnv,
            epoch: bad,
            type: "focus",
            payload: { focused: true },
          }).ok,
        ).toBe(false);
        expect(
          parseWebviewToHostMessage({
            ...baseEnv,
            type: "older",
            payload: { earliestSeq: bad },
          }).ok,
        ).toBe(false);
      }
    });

    it("rejects oversized draft text and oversized payload bytes", () => {
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "draft",
          payload: { draftVersion: 1, text: "a".repeat(MAX_DRAFT_CHARS + 1) },
        }).ok,
      ).toBe(false);

      // Multibyte chars within MAX_DRAFT_CHARS chars but exceeding MAX_EVENT_PAYLOAD_BYTES
      const hugeMultibyte = "中".repeat(MAX_DRAFT_CHARS);
      const res = parseWebviewToHostMessage({
        ...baseEnv,
        type: "draft",
        payload: { draftVersion: 1, text: hugeMultibyte },
      });
      if (new TextEncoder().encode(JSON.stringify(hugeMultibyte)).byteLength > MAX_EVENT_PAYLOAD_BYTES) {
        expect(res.ok).toBe(false);
      }

      // Definitely > 128 KB with 4-byte emoji repeated 32768 times (~131 KB)
      const hugeEmoji = "😀".repeat(MAX_DRAFT_CHARS);
      expect(
        parseWebviewToHostMessage({
          ...baseEnv,
          type: "draft",
          payload: { draftVersion: 1, text: hugeEmoji },
        }).ok,
      ).toBe(false);
    });
  });

  describe("parseHostToWebviewMessage", () => {
    it("accepts valid host messages", () => {
      const env = { v: 1, epoch: 1, binding: 1, revision: 5 };
      expect(
        parseHostToWebviewMessage({
          ...env,
          type: "sessionStatus",
          payload: {
            phase: "connected",
            userId: "u1",
            endpointsConfigured: true,
            workspaceTrusted: true,
            gitAvailable: true,
            boundGroupIds: ["g1"],
            defaultGroupId: "g1",
            unreadTotal: 0,
            trustedHostingDomains: ["github.com", "gitlab.com"],
          },
        }).ok,
      ).toBe(true);

      expect(
        parseHostToWebviewMessage({
          ...env,
          type: "sharePreview",
          payload: { preview: null },
        }).ok,
      ).toBe(true);

      expect(
        parseHostToWebviewMessage({
          ...env,
          type: "error",
          payload: {
            requestId: "r9",
            code: "OFFLINE",
            message: "当前离线",
            actions: ["retry", "dismiss"],
          },
        }).ok,
      ).toBe(true);

      expect(
        parseHostToWebviewMessage({
          ...env,
          type: "roster",
          payload: {
            friends: [{ userId: "u2", displayName: "Bob", pinned: false }],
            incomingRequests: [
              {
                fromUserId: "u3",
                toUserId: "u1",
                requestMessage: "hi",
                status: 0,
                createTime: 1000,
              },
            ],
            outgoingRequests: [
              {
                fromUserId: "u1",
                toUserId: "u4",
                requestMessage: "hello",
                status: -1,
                createTime: 2000,
              },
            ],
            groups: [{ groupId: "g1", groupName: "研发群" }],
            loading: false,
          },
        }).ok,
      ).toBe(true);

      expect(
        parseHostToWebviewMessage({
          ...env,
          type: "attachmentMedia",
          payload: {
            localId: "loc-1",
            attachmentId: "med_123",
            mimeType: "audio/webm",
            dataUrl: "data:audio/webm;base64,GkXfo59ChoEBQveBAULygQRC84EIQoKEd2VibUKHgQRChYECGFOAZwH/////////",
          },
        }).ok,
      ).toBe(true);

      expect(
        parseHostToWebviewMessage({
          ...env,
          type: "attachmentMedia",
          payload: {
            localId: "loc-1",
            attachmentId: "med_123",
            mimeType: "text/html",
            dataUrl: "data:text/html;base64,PHNjcmlwdD4=",
          },
        }).ok,
      ).toBe(false);

      expect(
        parseHostToWebviewMessage({
          ...env,
          type: "conversationDetail",
          payload: {
            conversationId: "g:grp-1",
            kind: "group",
            targetId: "grp-1",
            title: "研发群",
            pinned: true,
            receiveOpt: 1,
            maxSeq: 100,
            readSeq: 95,
            peerDeliveredSeq: 98,
            peerReadSeq: 95,
            isProjectGroup: true,
            isDefaultProjectGroup: false,
            groupDetail: {
              groupId: "grp-1",
              groupName: "研发群",
              notification: "每周五发版",
              memberCount: 2,
              myRoleLevel: 2,
              ownerUserId: "user-a",
            },
            members: [
              { userId: "user-a", displayName: "Alice", roleLevel: 2, muted: false },
              { userId: "user-b", displayName: "Bob", roleLevel: 1, muted: false },
            ],
            loading: false,
          },
        }).ok,
      ).toBe(true);
    });

    it("rejects extra fields and invalid enum values", () => {
      const env = { v: 1, epoch: 1, binding: 1, revision: 5 };
      expect(
        parseHostToWebviewMessage({
          ...env,
          type: "sessionStatus",
          payload: {
            phase: "connected",
            endpointsConfigured: true,
            workspaceTrusted: true,
            gitAvailable: true,
            boundGroupIds: [],
            unreadTotal: 0,
            token: "secret-should-be-rejected",
          },
        }).ok,
      ).toBe(false);

      expect(
        parseHostToWebviewMessage({
          ...env,
          type: "error",
          payload: {
            code: "E",
            message: "m",
            actions: ["runShell"],
          },
        }).ok,
      ).toBe(false);
    });
  });
});
