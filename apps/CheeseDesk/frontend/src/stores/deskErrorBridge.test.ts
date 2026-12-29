import { beforeEach, describe, expect, it } from "vitest";
import {
  ChatType,
  ContentType,
  DEFAULT_ERROR_TABLES,
  extractStructuredError,
  formatErrorDisplay,
  MessageStatus,
  ReceiveOption,
  resolveConversationPreview,
  resolveMessagePreview,
  resolvePreviewText,
  type ConversationRecord,
  type MessageRecord,
} from "@cheeseim/ui";
import { useDeskStore } from "./deskStore";

describe("T9 CheeseDesk Go-to-frontend error bridge & locale switching", () => {
  beforeEach(() => {
    useDeskStore.setState({
      preferences: {
        ...useDeskStore.getState().preferences,
        locale: "zh-CN",
      },
      toast: null,
      connectionState: "connected",
      reconnectAttempts: 0,
    });
  });

  it("extracts numeric code and requestId from Wails RuntimeError.cause", () => {
    const wailsRuntimeErr = Object.assign(new Error("im error code=1501"), {
      name: "RuntimeError",
      cause: {
        code: 1501,
        errorName: "MESSAGE_REVOKE_WINDOW_EXPIRED",
        requestId: "desk-req-1501",
        httpStatus: 409,
        kind: "platform",
        message: "Message can no longer be recalled because the time limit has expired.",
      },
    });

    useDeskStore.getState().showErrorToast?.(wailsRuntimeErr);
    const toast = useDeskStore.getState().toast;
    expect(toast?.error?.code).toBe(1501);
    expect(toast?.error?.requestId).toBe("desk-req-1501");
    expect(toast?.text).toContain(DEFAULT_ERROR_TABLES["zh-CN"].MESSAGE_REVOKE_WINDOW_EXPIRED);

    // 切换语言后无需重连即可直接按新语言重新渲染
    useDeskStore.setState({
      preferences: {
        ...useDeskStore.getState().preferences,
        locale: "en-US",
      },
    });
    const reRendered = formatErrorDisplay(
      useDeskStore.getState().preferences.locale,
      useDeskStore.getState().toast!.error!,
    );
    expect(reRendered).toContain(DEFAULT_ERROR_TABLES["en-US"].MESSAGE_REVOKE_WINDOW_EXPIRED);
    expect(reRendered).toContain("requestId=desk-req-1501");
  });

  it("handles unknown numeric code, offline network cause, and non-JSON proxy cause", () => {
    const unknown = extractStructuredError({
      cause: { code: 9999, requestId: "desk-9999", kind: "platform" },
    });
    expect(unknown.code).toBe(9999);
    expect(formatErrorDisplay("zh-CN", unknown)).toContain("code=9999");
    expect(formatErrorDisplay("en-US", unknown)).toContain(DEFAULT_ERROR_TABLES["en-US"].UNKNOWN);

    const offline = extractStructuredError({ cause: { kind: "network" } });
    expect(formatErrorDisplay("zh-CN", offline)).toBe(DEFAULT_ERROR_TABLES["zh-CN"].NETWORK_ERROR);
    expect(formatErrorDisplay("en-US", offline)).toBe(DEFAULT_ERROR_TABLES["en-US"].NETWORK_ERROR);

    const nonJson = extractStructuredError({
      cause: { code: 0, httpStatus: 502, requestId: "gw-502", kind: "non_json" },
    });
    expect(formatErrorDisplay("zh-CN", nonJson)).toContain(DEFAULT_ERROR_TABLES["zh-CN"].PROXY_ERROR);
    expect(formatErrorDisplay("en-US", nonJson)).toContain("HTTP 502");
  });

  it("renders MessagePreviewType previews in zh-CN and en-US and switches locale without reconnecting", () => {
    expect(resolvePreviewText({ previewType: "SYSTEM", locale: "zh-CN" })).toBe("系统通知");
    expect(resolvePreviewText({ previewType: "SYSTEM", locale: "en-US" })).toBe("System notification");
    expect(resolvePreviewText({ previewType: "IMAGE", locale: "zh-CN" })).toBe("[图片]");
    expect(resolvePreviewText({ previewType: "IMAGE", locale: "en-US" })).toBe("[Image]");
    expect(resolvePreviewText({ previewType: "VOICE", locale: "zh-CN" })).toBe("[语音]");
    expect(resolvePreviewText({ previewType: "VOICE", locale: "en-US" })).toBe("[Voice]");
    expect(resolvePreviewText({ previewType: "VIDEO", locale: "zh-CN" })).toBe("[视频]");
    expect(resolvePreviewText({ previewType: "VIDEO", locale: "en-US" })).toBe("[Video]");
    expect(resolvePreviewText({ previewType: "LOCATION", locale: "zh-CN" })).toBe("[位置]");
    expect(resolvePreviewText({ previewType: "LOCATION", locale: "en-US" })).toBe("[Location]");
    expect(
      resolvePreviewText({ previewType: "FILE", locale: "en-US", fallbackText: "[文件] design.zip" }),
    ).toBe("[File] design.zip");

    const peerRevokeConv: ConversationRecord = {
      conversationId: "s:u1:u2",
      conversationType: ChatType.PRIVATE,
      targetId: "u2",
      kind: "direct",
      title: "Bob",
      subtitle: "",
      lastMessagePreview: "对方撤回了一条消息",
      lastMessagePreviewType: "REVOKE",
      lastMessageSenderId: "u2",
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
    const selfRevokeMsg: MessageRecord = {
      localId: "m-rev",
      conversationId: "s:u1:u2",
      seq: 2,
      clientMsgId: "c-rev",
      serverMsgId: "s-rev",
      senderId: "u1",
      senderName: "Me",
      receiverId: "u2",
      groupId: "",
      contentType: ContentType.REVOKE_NOTIFY,
      chatType: ChatType.PRIVATE,
      text: "",
      previewType: "REVOKE",
      sendTime: 2000,
      createTime: 2000,
      status: MessageStatus.REVOKED,
      deliveryState: "delivered",
      revoked: true,
      revokeOperatorUserId: "u1",
    };

    useDeskStore.setState({
      session: {
        token: "",
        userId: "u1",
        deviceId: "desk-1",
        platformId: 3,
        nickname: "Me",
        loginMode: "phone",
      },
      conversations: [peerRevokeConv],
      activeMessages: [selfRevokeMsg],
    });

    let state = useDeskStore.getState();
    expect(resolveConversationPreview(state.conversations[0], state.preferences.locale, state.session?.userId)).toBe(
      "对方撤回了一条消息",
    );
    expect(resolveMessagePreview(state.activeMessages[0], state.preferences.locale, state.session?.userId)).toBe(
      "你撤回了一条消息",
    );

    useDeskStore.setState({
      preferences: {
        ...state.preferences,
        locale: "en-US",
      },
    });
    state = useDeskStore.getState();
    expect(state.connectionState).toBe("connected");
    expect(state.reconnectAttempts).toBe(0);
    expect(resolveConversationPreview(state.conversations[0], state.preferences.locale, state.session?.userId)).toBe(
      "Recalled a message",
    );
    expect(resolveMessagePreview(state.activeMessages[0], state.preferences.locale, state.session?.userId)).toBe(
      "You recalled a message",
    );
  });

  it("supports sent/committed/delivered/read/failed states, peerDeliveredSeq advancement, authoritative history protection, and post-ACK group rejection in deskStore", () => {
    const convId = "g:grp-1";
    useDeskStore.setState({
      session: {
        token: "",
        userId: "u1",
        deviceId: "desk-1",
        platformId: 3,
        nickname: "Me",
        loginMode: "phone",
      },
      activeConversationId: convId,
      conversations: [
        {
          conversationId: convId,
          conversationType: ChatType.GROUP,
          targetId: "grp-1",
          kind: "group",
          title: "Team",
          subtitle: "",
          lastMessagePreview: "",
          lastMessageTime: 1000,
          unreadCount: 0,
          pinned: false,
          receiveOpt: ReceiveOption.RECEIVE,
          notification: false,
          readSeq: 0,
          maxSeq: 12,
          peerReadSeq: 0,
          peerDeliveredSeq: 0,
          updatedAt: 1000,
        },
      ],
      activeMessages: [],
      failedMessageErrors: {},
    });

    // 1. 先合入乐观消息、sent 兼容消息与权威历史消息，再验证迟到乐观消息不会覆盖权威内容
    useDeskStore.getState().applyChatBatch({
      messagesByConv: {
        [convId]: [
          {
            id: "cli-10",
            conversationId: convId,
            seq: 0,
            clientMsgId: "cli-10",
            serverMsgId: "",
            senderId: "u1",
            senderLabel: "Me",
            contentType: 101,
            content: "draft-10",
            self: true,
            sendTime: 1000,
            createTime: 1000,
            deliveryState: "sending",
          },
          {
            id: "srv-10",
            conversationId: convId,
            seq: 10,
            clientMsgId: "cli-10",
            serverMsgId: "srv-10",
            senderId: "u1",
            senderLabel: "Me",
            contentType: 101,
            content: "authoritative-10",
            self: true,
            sendTime: 1050,
            createTime: 1050,
            deliveryState: "sent",
          },
          {
            id: "cli-10",
            conversationId: convId,
            seq: 0,
            clientMsgId: "cli-10",
            serverMsgId: "srv-10",
            senderId: "u1",
            senderLabel: "Me",
            contentType: 101,
            content: "stale-draft-10",
            self: true,
            sendTime: 999,
            createTime: 999,
            deliveryState: "broker_accepted",
          },
          {
            id: "srv-11",
            conversationId: convId,
            seq: 11,
            clientMsgId: "cli-11",
            serverMsgId: "srv-11",
            senderId: "u1",
            senderLabel: "Me",
            contentType: 101,
            content: "msg-11",
            self: true,
            sendTime: 1100,
            createTime: 1100,
            deliveryState: "committed",
          },
          {
            id: "cli-rej",
            conversationId: convId,
            seq: 0,
            clientMsgId: "cli-rej",
            serverMsgId: "srv-rej",
            senderId: "u1",
            senderLabel: "Me",
            contentType: 101,
            content: "muted msg",
            self: true,
            sendTime: 1200,
            createTime: 1200,
            deliveryState: "broker_accepted",
          },
        ],
      },
    } as never);

    let msgs = useDeskStore.getState().activeMessages;
    expect(msgs).toHaveLength(3);
    expect(msgs[0].text).toBe("authoritative-10");
    expect(msgs[0].deliveryState).toBe("sent");
    expect(msgs[1].deliveryState).toBe("committed");

    // 2. 会话快照推进 peerReadSeq=10, peerDeliveredSeq=11（无在线 deliveryUpdates），自动刷新活动消息状态
    useDeskStore.getState().applyChatBatch({
      conversations: [
        {
          conversationId: convId,
          title: "Team",
          kind: 1,
          lastMessagePreview: "msg-11",
          lastMessageTime: 1100,
          unreadCount: 0,
          syncedMaxSeq: 11,
          serverMaxSeq: 11,
          peerReadSeq: 10,
          peerDeliveredSeq: 11,
          pinned: false,
          notNotify: false,
          receiveOpt: 0,
        },
      ],
    } as never);

    expect(useDeskStore.getState().conversations[0].peerDeliveredSeq).toBe(11);
    msgs = useDeskStore.getState().activeMessages;
    expect(msgs[0].deliveryState).toBe("read");
    expect(msgs[1].deliveryState).toBe("delivered");

    // 3. ACK 后群禁言异步拒收（ContentType=7004），原乐观消息收敛为 failed 且记录结构化错误码 1104
    useDeskStore.getState().applyChatBatch({
      messagesByConv: {
        [convId]: [
          {
            id: "cli-rej",
            conversationId: convId,
            seq: 0,
            clientMsgId: "cli-rej",
            serverMsgId: "srv-rej",
            senderId: "u1",
            senderLabel: "Me",
            contentType: 101,
            content: "muted msg",
            self: true,
            sendTime: 1200,
            createTime: 1200,
            status: MessageStatus.FAILED,
            deliveryState: "failed",
            errorCode: 1104,
            errorReason: "You are muted in this group",
          },
        ],
      },
      sendRejections: [
        {
          conversationId: convId,
          serverMsgId: "srv-rej",
          clientMsgId: "cli-rej",
          senderId: "u1",
          code: 1104,
          permission: "GROUP_MEMBER_MUTED",
          reason: "You are muted in this group",
        },
      ],
    } as never);

    const stateAfterRej = useDeskStore.getState();
    const rejectedMsg = stateAfterRej.activeMessages.find((m) => m.clientMsgId === "cli-rej");
    expect(rejectedMsg?.deliveryState).toBe("failed");
    expect(rejectedMsg?.status).toBe(MessageStatus.FAILED);
    expect(rejectedMsg?.errorCode).toBe(1104);
    expect(stateAfterRej.failedMessageErrors?.["cli-rej"]?.code).toBe(1104);
    expect(stateAfterRej.toast?.text).toContain(DEFAULT_ERROR_TABLES["zh-CN"].GROUP_MEMBER_MUTED);
  });
});
