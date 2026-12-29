import { beforeEach, describe, expect, it } from "vitest";
import { CheeseSyncEngine, encodeUtf8, HttpApiError, WsCommandError } from "@cheeseim/sdk";
import {
  ChatType,
  ContentType,
  DEFAULT_ERROR_TABLES,
  extractStructuredError,
  formatErrorDisplay,
  lookupErrorKeyByCode,
  MessageStatus,
  ReceiveOption,
  resolveConversationPreview,
  resolveErrorMessage,
  resolveMessagePreview,
  resolvePreviewText,
  type ConversationRecord,
  type MessageRecord,
} from "@cheeseim/ui";
import errorCatalog from "../../../../contracts/errors/error-codes.json";
import enUS from "../../../../apps/shared/i18n/errors/en-US.json";
import zhCN from "../../../../apps/shared/i18n/errors/zh-CN.json";
import { useWebStore } from "../store/webStore";

describe("T9 shared error i18n & CheeseWeb adaptation", () => {
  beforeEach(() => {
    useWebStore.setState({
      preferences: {
        ...useWebStore.getState().preferences,
        locale: "zh-CN",
      },
      toast: null,
      reconnectAttempts: 0,
      connectionState: "connected",
    });
  });

  it("covers all 36 contract error codes and required fallback keys in both en-US and zh-CN", () => {
    expect(errorCatalog).toHaveLength(36);
    for (const entry of errorCatalog) {
      expect(lookupErrorKeyByCode(entry.code)).toBe(entry.name);
      expect((enUS as Record<string, string>)[entry.name]?.trim().length).toBeGreaterThan(0);
      expect((zhCN as Record<string, string>)[entry.name]?.trim().length).toBeGreaterThan(0);
    }
    for (const key of ["UNKNOWN", "NETWORK_ERROR", "PROXY_ERROR", "GENERIC_ERROR", "FAILED_MESSAGE_GENERIC"]) {
      expect((enUS as Record<string, string>)[key]?.trim().length).toBeGreaterThan(0);
      expect((zhCN as Record<string, string>)[key]?.trim().length).toBeGreaterThan(0);
    }
  });

  it("follows exact fallback order: current locale -> en-US -> trusted platform message -> local generic", () => {
    const customTables = {
      "zh-CN": {
        GENERIC_ERROR: "本地通用错误",
        ONLY_ZH: "仅中文",
      },
      "en-US": {
        GENERIC_ERROR: "Local generic error",
        ONLY_EN: "English fallback message",
      },
    };

    expect(
      resolveErrorMessage("zh-CN", { errorKey: "ONLY_ZH", trustedMessage: "Server safe hint" }, customTables),
    ).toBe("仅中文");
    expect(
      resolveErrorMessage("zh-CN", { errorKey: "ONLY_EN", trustedMessage: "Server safe hint" }, customTables),
    ).toBe("English fallback message");
    expect(
      resolveErrorMessage("zh-CN", { errorKey: "MISSING_BOTH", trustedMessage: "Server safe hint" }, customTables),
    ).toBe("Server safe hint");
    expect(
      resolveErrorMessage("zh-CN", { errorKey: "MISSING_BOTH" }, customTables),
    ).toBe("本地通用错误");
  });

  it("retains code and requestId on HttpApiError / WsCommandError and re-renders on locale toggle without reconnecting", () => {
    const wsErr = new WsCommandError(1501, "Server revoke expired", "req-ws-1501");
    useWebStore.getState().showErrorToast?.(wsErr);

    const toastZh = useWebStore.getState().toast;
    expect(toastZh?.error?.code).toBe(1501);
    expect(toastZh?.error?.requestId).toBe("req-ws-1501");
    expect(toastZh?.text).toContain(DEFAULT_ERROR_TABLES["zh-CN"].MESSAGE_REVOKE_WINDOW_EXPIRED);

    // 切换语言无需重连即可按保存的错误码重新渲染
    useWebStore.getState().updatePreferences({ locale: "en-US" });
    const stateAfter = useWebStore.getState();
    expect(stateAfter.connectionState).toBe("connected");
    expect(stateAfter.reconnectAttempts).toBe(0);
    expect(formatErrorDisplay(stateAfter.preferences.locale, stateAfter.toast!.error!)).toContain(
      DEFAULT_ERROR_TABLES["en-US"].MESSAGE_REVOKE_WINDOW_EXPIRED,
    );

    const httpErr = new HttpApiError(403, "Denied", { code: 1012, requestId: "req-http-1012" });
    useWebStore.getState().showErrorToast?.(httpErr);
    expect(useWebStore.getState().toast?.error?.code).toBe(1012);
    expect(useWebStore.getState().toast?.error?.httpStatus).toBe(403);
    expect(useWebStore.getState().toast?.text).toContain(DEFAULT_ERROR_TABLES["en-US"].ACCESS_DENIED);
  });

  it("handles unknown codes, network failures, non-JSON proxy errors, and historical failed messages", () => {
    const unknownInfo = extractStructuredError(
      new WsCommandError(9999, "Protocol error (9999)", "req-9999"),
    );
    expect(unknownInfo.code).toBe(9999);
    expect(unknownInfo.requestId).toBe("req-9999");
    expect(formatErrorDisplay("zh-CN", unknownInfo)).toContain("code=9999");
    expect(formatErrorDisplay("zh-CN", unknownInfo)).toContain("requestId=req-9999");
    expect(formatErrorDisplay("zh-CN", unknownInfo)).toContain(DEFAULT_ERROR_TABLES["zh-CN"].UNKNOWN);
    expect(formatErrorDisplay("en-US", unknownInfo)).toContain(DEFAULT_ERROR_TABLES["en-US"].UNKNOWN);

    const networkInfo = extractStructuredError(new TypeError("Failed to fetch"));
    expect(networkInfo.kind).toBe("network");
    expect(resolveErrorMessage("zh-CN", networkInfo)).toBe(DEFAULT_ERROR_TABLES["zh-CN"].NETWORK_ERROR);
    expect(resolveErrorMessage("en-US", networkInfo)).toBe(DEFAULT_ERROR_TABLES["en-US"].NETWORK_ERROR);

    const proxyInfo = extractStructuredError(
      new HttpApiError(502, "HTTP 502", { code: 0, requestId: "gw-502" }),
    );
    expect(proxyInfo.kind).toBe("non_json");
    expect(formatErrorDisplay("zh-CN", proxyInfo)).toContain(DEFAULT_ERROR_TABLES["zh-CN"].PROXY_ERROR);
    expect(formatErrorDisplay("en-US", proxyInfo)).toContain("HTTP 502");

    // 历史失败消息无错误码时使用通用提示，不解析文本还原码值
    expect(resolveErrorMessage("zh-CN", { fallbackKey: "FAILED_MESSAGE_GENERIC" })).toBe(
      DEFAULT_ERROR_TABLES["zh-CN"].FAILED_MESSAGE_GENERIC,
    );
    expect(resolveErrorMessage("en-US", { fallbackKey: "FAILED_MESSAGE_GENERIC" })).toBe(
      DEFAULT_ERROR_TABLES["en-US"].FAILED_MESSAGE_GENERIC,
    );
  });

  it("resolves MessagePreviewType across zh-CN and en-US and re-renders conversation/message previews on locale toggle without reconnecting", () => {
    const types = [
      { type: "SYSTEM", zh: "系统通知", en: "System notification" },
      { type: "IMAGE", zh: "[图片]", en: "[Image]" },
      { type: "VOICE", zh: "[语音]", en: "[Voice]" },
      { type: "VIDEO", zh: "[视频]", en: "[Video]" },
      { type: "LOCATION", zh: "[位置]", en: "[Location]" },
    ];
    for (const item of types) {
      expect(resolvePreviewText({ previewType: item.type, locale: "zh-CN" })).toBe(item.zh);
      expect(resolvePreviewText({ previewType: item.type, locale: "en-US" })).toBe(item.en);
    }

    // FILE 保留文件名
    expect(
      resolvePreviewText({ previewType: "FILE", locale: "zh-CN", fallbackText: "[File] report.pdf" }),
    ).toBe("[文件] report.pdf");
    expect(
      resolvePreviewText({ previewType: "FILE", locale: "en-US", fallbackText: "[文件] report.pdf" }),
    ).toBe("[File] report.pdf");

    // REVOKE 区分己方与对方
    expect(resolvePreviewText({ previewType: "REVOKE", isSelf: true, locale: "zh-CN" })).toBe("你撤回了一条消息");
    expect(resolvePreviewText({ previewType: "REVOKE", isSelf: true, locale: "en-US" })).toBe("You recalled a message");
    expect(resolvePreviewText({ previewType: "REVOKE", isSelf: false, locale: "zh-CN" })).toBe("对方撤回了一条消息");
    expect(resolvePreviewText({ previewType: "REVOKE", isSelf: false, locale: "en-US" })).toBe("Recalled a message");

    const convSelfRevoke: ConversationRecord = {
      conversationId: "s:u1:u2",
      conversationType: ChatType.PRIVATE,
      targetId: "u2",
      kind: "direct",
      title: "Alice",
      subtitle: "",
      lastMessagePreview: "你撤回了一条消息",
      lastMessagePreviewType: "REVOKE",
      lastMessageSenderId: "u1",
      lastMessageTime: 1000,
      unreadCount: 0,
      pinned: false,
      receiveOpt: ReceiveOption.RECEIVE,
      notification: false,
      readSeq: 1,
      maxSeq: 1,
      peerReadSeq: 1,
      peerDeliveredSeq: 1,
      updatedAt: 1000,
    };
    const msgFile: MessageRecord = {
      localId: "m-file",
      conversationId: "s:u1:u2",
      seq: 2,
      clientMsgId: "c-2",
      serverMsgId: "s-2",
      senderId: "u2",
      senderName: "Alice",
      receiverId: "u1",
      groupId: "",
      contentType: ContentType.FILE,
      chatType: ChatType.PRIVATE,
      text: JSON.stringify({ attachmentId: "att-1", fileName: "spec.pdf" }),
      previewType: "FILE",
      sendTime: 2000,
      createTime: 2000,
      status: MessageStatus.DELIVERED,
      deliveryState: "delivered",
      revoked: false,
    };

    useWebStore.setState({
      session: {
        token: "t",
        userId: "u1",
        deviceId: "d1",
        platformId: 5,
        nickname: "Me",
        loginMode: "token",
      },
      conversations: [convSelfRevoke],
      activeMessages: [msgFile],
    });

    let state = useWebStore.getState();
    expect(resolveConversationPreview(state.conversations[0], state.preferences.locale, state.session?.userId)).toBe(
      "你撤回了一条消息",
    );
    expect(resolveMessagePreview(state.activeMessages[0], state.preferences.locale, state.session?.userId)).toBe(
      "[文件] spec.pdf",
    );

    useWebStore.getState().updatePreferences({ locale: "en-US" });
    state = useWebStore.getState();
    expect(state.connectionState).toBe("connected");
    expect(state.reconnectAttempts).toBe(0);
    expect(resolveConversationPreview(state.conversations[0], state.preferences.locale, state.session?.userId)).toBe(
      "You recalled a message",
    );
    expect(resolveMessagePreview(state.activeMessages[0], state.preferences.locale, state.session?.userId)).toBe(
      "[File] spec.pdf",
    );
  });

  it("consumes TS SDK peerDeliveredSeq offline recovery and post-ACK group send rejection in CheeseWeb", async () => {
    const convId = "s:u1:u2";
    const groupConvId = "g:g1";
    let conversations: ConversationRecord[] = [];
    let activeMessages: MessageRecord[] = [];
    const rejectedEvents: Array<{ code: number; clientMsgId: string; reason?: string }> = [];

    const engine = new CheeseSyncEngine(
      { apiBaseUrl: "http://127.0.0.1:18079", wsUrl: "ws://127.0.0.1:5147/ws", serverApiSecret: "" },
      {
        onConversationsChanged: (next) => {
          conversations = next;
        },
        onMessagesChanged: (cid, next) => {
          if (cid === convId || cid === groupConvId) {
            activeMessages = next;
          }
        },
        onMessageSendRejected: (payload) => {
          rejectedEvents.push(payload);
          const info = extractStructuredError(
            {
              code: payload.code,
              trustedMessage: payload.reason || payload.permission,
              kind: payload.code > 0 ? "platform" : "unknown",
            },
            "MSG_SEND_FAILED",
          );
          useWebStore.setState({
            failedMessageErrors: {
              ...useWebStore.getState().failedMessageErrors,
              [payload.clientMsgId]: info,
            },
          });
          useWebStore.getState().showErrorToast?.(
            {
              code: payload.code,
              trustedMessage: payload.reason || payload.permission,
              kind: "platform",
            },
            "MSG_SEND_FAILED",
          );
        },
      },
      {
        fetch: async (input) => {
          const url = String(input);
          if (url.includes("/conversations/sync/incremental")) {
            return new Response(
              JSON.stringify({
                versionId: "v1",
                version: 1,
                idHash: 1,
                full: false,
                insert: [],
                update: [],
                delete: [],
              }),
              { status: 200, headers: { "Content-Type": "application/json" } },
            );
          }
          if (url.includes("/read-snapshots")) {
            return new Response(
              JSON.stringify([
                {
                  conversationId: convId,
                  readSeq: 1,
                  maxSeq: 2,
                  unreadCount: 0,
                  peerDeliveredSeq: 2,
                },
              ]),
              { status: 200, headers: { "Content-Type": "application/json" } },
            );
          }
          if (url.includes("/max-seqs")) {
            return new Response(
              JSON.stringify([{ conversationId: convId, maxSeq: 2 }]),
              { status: 200, headers: { "Content-Type": "application/json" } },
            );
          }
          if (url.includes("/control-events")) {
            return new Response(
              JSON.stringify({ events: [], nextCursor: 0, hasMore: false }),
              { status: 200, headers: { "Content-Type": "application/json" } },
            );
          }
          if (url.includes("/settings")) {
            return new Response(
              JSON.stringify({ receiveOpt: 0 }),
              { status: 200, headers: { "Content-Type": "application/json" } },
            );
          }
          if (url.includes("/users/me")) {
            return new Response(
              JSON.stringify({ userId: "u1", nickname: "Alice" }),
              { status: 200, headers: { "Content-Type": "application/json" } },
            );
          }
          return new Response(JSON.stringify([]), {
            status: 200,
            headers: { "Content-Type": "application/json" },
          });
        },
        webSocket: class FakeWS {
          readyState = 1;
          binaryType = "arraybuffer";
          onopen = null;
          onmessage = null;
          onerror = null;
          onclose = null;
          send() {}
          close() {}
        } as never,
      },
    );

    await engine.start({
      token: "tok-u1",
      userId: "u1",
      deviceId: "web-1",
      platformId: 5,
      nickname: "Alice",
      loginMode: "token",
    });

    // 收到己方已定序回显 seq=2，结合 /read-snapshots 的 peerDeliveredSeq=2 自动收敛为 delivered
    engine.handleIncomingWsMessage({
      seq: 2,
      clientMsgId: "c-2",
      serverMsgId: "s-2",
      senderId: "u1",
      receiverId: "u2",
      chatType: ChatType.PRIVATE,
      contentType: ContentType.TEXT,
      content: encodeUtf8("hello delivered"),
      sendTime: 2000,
      createTime: 2000,
    });
    expect(conversations.find((c) => c.conversationId === convId)?.peerDeliveredSeq).toBe(2);
    expect(activeMessages.find((m) => m.serverMsgId === "s-2")?.deliveryState).toBe("delivered");

    // 群聊先有一条 broker_accepted 的乐观消息（seq=0），随后收到 ContentType=7004 拒收控制帧
    engine.handleIncomingWsMessage({
      seq: 0,
      clientMsgId: "c-grp-rej",
      serverMsgId: "s-grp-rej",
      senderId: "u1",
      groupId: "g1",
      chatType: ChatType.GROUP,
      contentType: ContentType.TEXT,
      content: encodeUtf8("blocked in group"),
      sendTime: 3000,
      createTime: 3000,
    });
    engine.handleIncomingWsMessage({
      chatType: ChatType.GROUP,
      groupId: "g1",
      contentType: ContentType.MESSAGE_SEND_REJECTED,
      content: encodeUtf8(
        JSON.stringify({
          conversationId: groupConvId,
          serverMsgId: "s-grp-rej",
          clientMsgId: "c-grp-rej",
          senderId: "u1",
          code: 1104,
          permission: "GROUP_MEMBER_MUTED",
          reason: "Muted by admin",
          rejectedAt: 3100,
        }),
      ),
    });

    expect(rejectedEvents).toHaveLength(1);
    const failedMsg = engine.getMessages(groupConvId).find((m) => m.clientMsgId === "c-grp-rej");
    expect(failedMsg?.deliveryState).toBe("failed");
    expect(failedMsg?.errorCode).toBe(1104);
    expect(failedMsg?.errorReason).toBe("Muted by admin");
    expect(useWebStore.getState().failedMessageErrors?.["c-grp-rej"]?.code).toBe(1104);
    expect(useWebStore.getState().toast?.text).toContain(DEFAULT_ERROR_TABLES["zh-CN"].GROUP_MEMBER_MUTED);

    await engine.stop();
  });
});
