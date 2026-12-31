import { describe, expect, it } from "vitest";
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
          type: "uiAction",
          payload: { action: "openSideChat" },
        },
        {
          ...baseEnv,
          type: "logPreviewEdit",
          payload: { previewId: "prev-2", editedText: "trimmed log line" },
        },
      ];

      for (const msg of validMessages) {
        const res = parseWebviewToHostMessage(msg);
        expect(res.ok, `expected valid for ${msg.type}`).toBe(true);
      }
    });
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
