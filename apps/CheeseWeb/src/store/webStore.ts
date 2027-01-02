import { create } from "zustand";
import { CheeseSyncEngine, decodeImTokenClaims } from "@cheeseim/sdk";
import {
  extractStructuredError,
  formatErrorDisplay,
  normalizeAppLocale,
  readImageDimensions,
  resolveMessagePreview,
} from "@cheeseim/ui";
import {
  getOrCreateWebDeviceId,
  loadEndpoints,
  loadPreferences,
  loadSession,
  saveEndpoints,
  savePreferences,
  saveSession,
} from "../engine/storage";
import {
  type DiagnosticsSnapshot,
  type EndpointConfig,
  type IMUIStore,
  type MessageRecord,
  PlatformType,
  type Preferences,
  type RosterSnapshot,
  type SearchMessageHit,
  type SessionState,
  type UIDiagnostics,
} from "../types/im";
import {
  applyVisualPreferences,
  buildDirectConversationId,
  buildGroupConversationId,
  resolveEffectiveTheme,
} from "../utils/format";

export { applyVisualPreferences, resolveEffectiveTheme };

const emptyRoster: RosterSnapshot = {
  friends: [],
  incomingRequests: [],
  outgoingRequests: [],
  groups: [],
};

let toastSeq = 1;
const typingTimers = new Map<string, ReturnType<typeof setTimeout>>();
let lastCommandErrorNotice: { message: string; at: number } | null = null;

function playSubtleChime(): void {
  try {
    const AudioCtx =
      window.AudioContext ||
      (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
    if (!AudioCtx) return;
    const ctx = new AudioCtx();
    const osc = ctx.createOscillator();
    const gain = ctx.createGain();
    osc.type = "sine";
    osc.frequency.setValueAtTime(740, ctx.currentTime);
    osc.frequency.exponentialRampToValueAtTime(987.77, ctx.currentTime + 0.07);
    gain.gain.setValueAtTime(0.035, ctx.currentTime);
    gain.gain.exponentialRampToValueAtTime(0.0001, ctx.currentTime + 0.16);
    osc.connect(gain);
    gain.connect(ctx.destination);
    osc.start();
    osc.stop(ctx.currentTime + 0.17);
    window.setTimeout(() => void ctx.close().catch(() => {}), 260);
  } catch {
    // 忽略浏览器自动播放策略限制
  }
}

export interface WebStoreState extends IMUIStore {
  endpoints: EndpointConfig;
  preferences: Preferences;

  init: () => Promise<void>;
  updateEndpoints: (patch: Partial<EndpointConfig>) => void;
  updatePreferences: (patch: Partial<Preferences>) => void;

  getDiagnostics: () => DiagnosticsSnapshot;
  getAllCachedMessages: () => Record<string, MessageRecord[]>;
}

function isChatViewportFocused(): boolean {
  if (typeof document === "undefined") return true;
  if (document.visibilityState !== "visible") return false;
  return typeof document.hasFocus === "function" ? document.hasFocus() : true;
}

function isActivelyViewingConversation(
  state: Pick<WebStoreState, "navTab" | "activeConversationId">,
  conversationId: string,
): boolean {
  return (
    state.navTab === "chats" &&
    state.activeConversationId === conversationId &&
    isChatViewportFocused()
  );
}

let engineInstance: CheeseSyncEngine | null = null;

function ensureEngine(get: () => WebStoreState, set: (partial: Partial<WebStoreState>) => void): CheeseSyncEngine {
  if (engineInstance) return engineInstance;
  engineInstance = new CheeseSyncEngine(get().endpoints, {
    onConversationsChanged: (conversations) => {
      set({ conversations });
    },
    onMessagesChanged: (conversationId, messages) => {
      if (get().activeConversationId === conversationId) {
        const minSeq = messages.reduce(
          (min, m) => (m.seq > 0 ? Math.min(min, m.seq) : min),
          Number.MAX_SAFE_INTEGER,
        );
        set({
          activeMessages: messages,
          hasMoreOlder: minSeq !== Number.MAX_SAFE_INTEGER && minSeq > 1,
        });
      }
    },
    onRosterChanged: (roster) => set({ roster }),
    onBlacklistChanged: (blacklist) => set({ blacklist }),
    onUserReceiveOptChanged: (userReceiveOpt) => set({ userReceiveOpt }),
    onConnectionChanged: (connectionState, reconnectAttempts) => {
      set({ connectionState, reconnectAttempts });
    },
    onLatencyChanged: (latencyMs) => set({ latencyMs }),
    onTypingChanged: (conversationId, typing) => {
      const prevTimer = typingTimers.get(conversationId);
      if (prevTimer) {
        clearTimeout(prevTimer);
        typingTimers.delete(conversationId);
      }
      const nextMap = { ...get().typingByConv };
      if (!typing) {
        delete nextMap[conversationId];
      } else {
        nextMap[conversationId] = typing;
        const ttl = Math.max(1000, typing.expiresAt - Date.now());
        const timer = setTimeout(() => {
          typingTimers.delete(conversationId);
          const current = { ...get().typingByConv };
          delete current[conversationId];
          set({ typingByConv: current });
        }, ttl);
        typingTimers.set(conversationId, timer);
      }
      set({ typingByConv: nextMap });
    },
    onIncomingMessage: (conversationId, message) => {
      const st = get();
      if (
        st.preferences.soundEnabled &&
        st.session &&
        message.senderId !== st.session.userId &&
        !isActivelyViewingConversation(st, conversationId)
      ) {
        playSubtleChime();
      }
    },
    onMessageSendRejected: (payload) => {
      const st = get();
      const info = extractStructuredError(
        {
          code: payload.code || 0,
          trustedMessage: payload.reason || payload.permission || undefined,
          kind: payload.code > 0 ? "platform" : "unknown",
        },
        "MSG_SEND_FAILED",
      );
      const nextErrors = { ...(st.failedMessageErrors ?? {}) };
      if (payload.clientMsgId) {
        nextErrors[payload.clientMsgId] = info;
      }
      if (payload.serverMsgId) {
        nextErrors[payload.serverMsgId] = info;
      }
      set({ failedMessageErrors: nextErrors });
      const locale = normalizeAppLocale(st.preferences.locale);
      st.showToast("error", formatErrorDisplay(locale, info), info);
    },
    onGroupDismissed: (groupId, groupName) => {
      const convId = buildGroupConversationId(groupId);
      const st = get();
      const nextDrafts = { ...st.draftsByConv };
      delete nextDrafts[convId];
      const clearReply = st.activeConversationId === convId && st.replyTarget !== null;
      set({
        draftsByConv: nextDrafts,
        ...(clearReply ? { replyTarget: null } : {}),
      });
      const label = groupName && groupName !== groupId ? `「${groupName}」` : ` ${groupId} `;
      st.showToast("warn", `群聊${label}已解散`);
    },
    isConversationActivelyViewed: (conversationId) =>
      isActivelyViewingConversation(get(), conversationId),
    onForceLogout: (reason) => {
      const normalizedReason =
        !reason || reason.trim().toUpperCase() === "LOGOUT"
          ? "当前会话已下线，请重新登录"
          : reason;
      saveSession(null);
      set({
        session: null,
        connectionState: "disconnected",
        activeConversationId: "",
        activeMessages: [],
        conversations: [],
        forceLogoutNotice: normalizedReason,
      });
    },
    onProfileUpdated: (nickname, avatarUrl) => {
      const cur = get().session;
      if (!cur) return;
      const nextNick = nickname || cur.nickname;
      const nextAvatar = avatarUrl !== undefined ? avatarUrl : cur.avatarUrl;
      if (cur.nickname === nextNick && cur.avatarUrl === nextAvatar) return;
      const nextSession = { ...cur, nickname: nextNick, avatarUrl: nextAvatar };
      saveSession(nextSession);
      set({ session: nextSession });
    },
    onUserAvatarsChanged: (userAvatars) => {
      set({ userAvatars });
    },
    onCommandError: (err) => {
      lastCommandErrorNotice = {
        message: err.message || `Protocol error (${err.code})`,
        at: Date.now(),
      };
      get().showErrorToast?.(err);
    },
    onError: (msg) => {
      if (
        lastCommandErrorNotice &&
        Date.now() - lastCommandErrorNotice.at < 200 &&
        lastCommandErrorNotice.message === msg
      ) {
        return;
      }
      get().showErrorToast?.(new Error(msg));
    },
  }, { readImageDimensions });
  return engineInstance;
}

export const useWebStore = create<WebStoreState>((set, get) => ({
  session: loadSession(),
  endpoints: loadEndpoints(),
  preferences: loadPreferences(),
  connectionState: "disconnected",
  reconnectAttempts: 0,
  latencyMs: null,
  navTab: "chats",

  conversations: [],
  activeConversationId: "",
  activeMessages: [],
  loadingMessages: false,
  loadingOlder: false,
  hasMoreOlder: false,
  typingByConv: {},
  draftsByConv: {},
  replyTarget: null,

  roster: emptyRoster,
  blacklist: [],
  userReceiveOpt: 0,
  userAvatars: {},

  searchOpen: false,
  inspectorOpen: false,
  createGroupOpen: false,
  addFriendOpen: false,
  toast: null,
  forceLogoutNotice: null,
  authBusy: false,
  failedMessageErrors: {},

  init: async () => {
    applyVisualPreferences(get().preferences);
    const existingSession = get().session;
    if (existingSession) {
      const engine = ensureEngine(get, set);
      await engine.start(existingSession);
    }
  },

  updateEndpoints: (patch) => {
    const next = { ...get().endpoints, ...patch };
    saveEndpoints(next);
    set({ endpoints: next });
    if (engineInstance) {
      engineInstance.updateEndpoints(next);
    }
  },

  updatePreferences: (patch) => {
    const next = { ...get().preferences, ...patch };
    savePreferences(next);
    applyVisualPreferences(next);
    set({ preferences: next });
  },

  loginWithPhone: async (phone, password) => {
    set({ authBusy: true, forceLogoutNotice: null });
    try {
      const engine = ensureEngine(get, set);
      engine.updateEndpoints(get().endpoints);
      const deviceId = getOrCreateWebDeviceId();
      const result = await engine.http.loginWithPhone(
        get().endpoints.serverApiSecret,
        phone,
        password,
        deviceId,
        PlatformType.WEB,
      );
      let sessionId: string | undefined;
      try {
        sessionId = decodeImTokenClaims(result.token).jti;
      } catch {
        // 忽略可选 jti
      }
      const session: SessionState = {
        token: result.token,
        userId: result.userId,
        deviceId,
        platformId: PlatformType.WEB,
        nickname: result.nickname,
        sessionId,
        expireAt: result.expireAt,
        loginMode: "phone",
      };
      saveSession(session);
      set({ session, navTab: "chats" });
      await engine.start(session);
    } finally {
      set({ authBusy: false });
    }
  },

  loginWithToken: async (rawToken) => {
    set({ authBusy: true, forceLogoutNotice: null });
    try {
      const token = rawToken.trim().replace(/^Bearer\s+/i, "");
      const claims = decodeImTokenClaims(token);
      const session: SessionState = {
        token,
        userId: claims.sub,
        deviceId: claims.did,
        platformId: claims.pid,
        nickname: claims.sub,
        sessionId: claims.jti,
        expireAt: claims.exp ? claims.exp * 1000 : undefined,
        loginMode: "token",
      };
      const engine = ensureEngine(get, set);
      engine.updateEndpoints(get().endpoints);
      saveSession(session);
      set({ session, navTab: "chats" });
      await engine.start(session);
    } finally {
      set({ authBusy: false });
    }
  },

  logout: async (clearRemote = true) => {
    const session = get().session;
    const engine = ensureEngine(get, set);
    // 先断开当前长连接，避免远程注销回推的 FORCE_LOGOUT(LOGOUT) 被误判为异常踢出
    await engine.stop(true);
    if (clearRemote && session) {
      await engine.http.logout(session.token).catch(() => {});
    }
    saveSession(null);
    set({
      session: null,
      connectionState: "disconnected",
      reconnectAttempts: 0,
      latencyMs: null,
      forceLogoutNotice: null,
      conversations: [],
      activeConversationId: "",
      activeMessages: [],
      roster: emptyRoster,
      blacklist: [],
      typingByConv: {},
      draftsByConv: {},
      replyTarget: null,
      inspectorOpen: false,
      searchOpen: false,
    });
  },

  reconnect: () => {
    const engine = ensureEngine(get, set);
    engine.reconnect();
  },

  setNavTab: (navTab) => {
    set({ navTab });
    if (navTab === "chats") {
      void get().syncActiveConversationRead();
    }
  },
  setSearchOpen: (searchOpen) => set({ searchOpen }),
  setInspectorOpen: (inspectorOpen) => set({ inspectorOpen }),
  setCreateGroupOpen: (createGroupOpen) => set({ createGroupOpen }),
  setAddFriendOpen: (addFriendOpen) => set({ addFriendOpen }),
  setReplyTarget: (replyTarget) => set({ replyTarget }),
  clearForceLogoutNotice: () => set({ forceLogoutNotice: null }),

  setDraft: (conversationId, text) => {
    const draftsByConv = { ...get().draftsByConv };
    if (text) draftsByConv[conversationId] = text;
    else delete draftsByConv[conversationId];
    set({ draftsByConv });
  },

  showToast: (kind, text, error) => {
    const id = toastSeq++;
    set({ toast: { id, kind, text, error } });
    setTimeout(() => {
      if (get().toast?.id === id) {
        set({ toast: null });
      }
    }, 3600);
  },

  showErrorToast: (err, fallbackKey = "GENERIC_ERROR") => {
    const locale = normalizeAppLocale(get().preferences.locale);
    const info = extractStructuredError(err, fallbackKey);
    get().showToast("error", formatErrorDisplay(locale, info), info);
  },

  clearToast: () => set({ toast: null }),

  selectConversation: async (conversationId) => {
    const engine = ensureEngine(get, set);
    engine.setActiveConversation(conversationId);
    const cached = engine.getMessages(conversationId);
    const minSeq = cached.reduce(
      (min, m) => (m.seq > 0 ? Math.min(min, m.seq) : min),
      Number.MAX_SAFE_INTEGER,
    );
    set({
      navTab: "chats",
      activeConversationId: conversationId,
      activeMessages: cached,
      loadingMessages: cached.length === 0,
      hasMoreOlder: minSeq !== Number.MAX_SAFE_INTEGER && minSeq > 1,
      replyTarget: null,
    });

    try {
      const latest = await engine.pullLatestMessages(conversationId);
      if (get().activeConversationId === conversationId) {
        const nextMinSeq = latest.reduce(
          (min, m) => (m.seq > 0 ? Math.min(min, m.seq) : min),
          Number.MAX_SAFE_INTEGER,
        );
        set({
          activeMessages: latest,
          hasMoreOlder: nextMinSeq !== Number.MAX_SAFE_INTEGER && nextMinSeq > 1,
        });
      }
      if (isActivelyViewingConversation(get(), conversationId)) {
        await engine.markConversationRead(conversationId);
      }
    } catch (err) {
      get().showErrorToast?.(err);
    } finally {
      if (get().activeConversationId === conversationId) {
        set({ loadingMessages: false });
      }
    }
  },

  syncActiveConversationRead: async () => {
    const st = get();
    const convId = st.activeConversationId;
    if (!convId || !st.session) return;
    if (!isActivelyViewingConversation(st, convId)) return;
    const engine = ensureEngine(get, set);
    await engine.markConversationRead(convId);
  },

  openDirectChat: async (targetUserId, title) => {
    const selfId = get().session?.userId;
    if (!selfId || !targetUserId.trim()) return;
    const convId = buildDirectConversationId(selfId, targetUserId.trim());
    const engine = ensureEngine(get, set);
    engine.ensureConversationRecord(convId, title || targetUserId.trim());
    await get().selectConversation(convId);
  },

  openGroupChat: async (groupId, groupName) => {
    if (!groupId.trim()) return;
    const convId = buildGroupConversationId(groupId.trim());
    const engine = ensureEngine(get, set);
    engine.ensureConversationRecord(convId, groupName || groupId.trim());
    await get().selectConversation(convId);
  },

  loadOlderMessages: async () => {
    const convId = get().activeConversationId;
    if (!convId || get().loadingOlder) return;
    set({ loadingOlder: true });
    try {
      const engine = ensureEngine(get, set);
      const res = await engine.loadOlderMessages(convId);
      if (get().activeConversationId === convId) {
        set({ hasMoreOlder: res.hasMore });
      }
    } catch (err) {
      get().showErrorToast?.(err);
    } finally {
      set({ loadingOlder: false });
    }
  },

  sendText: async (conversationId, text) => {
    const engine = ensureEngine(get, set);
    const reply = get().replyTarget;
    set({ replyTarget: null });
    get().setDraft(conversationId, "");
    try {
      await engine.sendTextMessage(
        conversationId,
        text,
        reply ? { serverMsgId: reply.serverMsgId, preview: reply.preview } : undefined,
      );
    } catch (err) {
      const info = extractStructuredError(err);
      const latestFailed = [...get().activeMessages]
        .reverse()
        .find((m) => m.conversationId === conversationId && m.deliveryState === "failed");
      if (latestFailed) {
        const key = latestFailed.clientMsgId || latestFailed.localId;
        set({
          failedMessageErrors: {
            ...get().failedMessageErrors,
            [key]: info,
          },
        });
      }
      get().showErrorToast?.(err);
    }
  },

  sendMediaFile: async (conversationId, file, mediaType, meta) => {
    const engine = ensureEngine(get, set);
    const reply = get().replyTarget;
    set({ replyTarget: null });
    try {
      await engine.sendMediaFile(
        conversationId,
        file,
        mediaType,
        reply ? { serverMsgId: reply.serverMsgId, preview: reply.preview } : undefined,
        meta?.durationMs ? { durationMs: meta.durationMs } : undefined,
      );
    } catch (err) {
      const info = extractStructuredError(err);
      const latestFailed = [...get().activeMessages]
        .reverse()
        .find((m) => m.conversationId === conversationId && m.deliveryState === "failed");
      if (latestFailed) {
        const key = latestFailed.clientMsgId || latestFailed.localId;
        set({
          failedMessageErrors: {
            ...get().failedMessageErrors,
            [key]: info,
          },
        });
      }
      get().showErrorToast?.(err);
    }
  },

  getMediaDownloadUrl: async (mediaId, variant) => {
    const engine = ensureEngine(get, set);
    return engine.getMediaDownloadUrl(mediaId, variant);
  },

  batchResolveMediaUrls: async (mediaIds, variant) => {
    const engine = ensureEngine(get, set);
    return engine.batchResolveMediaUrls(mediaIds, variant);
  },

  revokeMessage: async (conversationId, serverMsgId) => {
    const engine = ensureEngine(get, set);
    try {
      await engine.revokeMessage(conversationId, serverMsgId);
      get().showToast("info", "已撤回消息");
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  sendTyping: (conversationId, starting) => {
    const engine = ensureEngine(get, set);
    engine.sendTyping(conversationId, starting);
  },

  setConversationPinned: async (conversationId, pinned) => {
    const engine = ensureEngine(get, set);
    try {
      await engine.setConversationPinned(conversationId, pinned);
      get().showToast("info", pinned ? "已置顶会话" : "已取消置顶");
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  setConversationReceiveOpt: async (conversationId, recvMsgOpt) => {
    const engine = ensureEngine(get, set);
    try {
      await engine.setConversationReceiveOpt(conversationId, recvMsgOpt);
      get().showToast("info", "已更新会话接收设置");
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  deleteConversation: async (conversationId) => {
    const engine = ensureEngine(get, set);
    try {
      await engine.deleteConversation(conversationId);
      if (get().activeConversationId === conversationId) {
        engine.setActiveConversation("");
        set({ activeConversationId: "", activeMessages: [], inspectorOpen: false });
      }
      get().showToast("info", "已删除会话");
    } catch (err) {
      get().showErrorToast?.(err);
    }
  },

  refreshRoster: async () => {
    const engine = ensureEngine(get, set);
    await Promise.allSettled([
      engine.refreshRoster(),
      engine.refreshBlacklist(),
      engine.refreshMyProfile(),
    ]);
  },

  sendFriendRequest: async (friendUserId, message) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.sendFriendRequest(session.token, friendUserId, message);
    await engine.refreshRoster();
    get().showToast("info", "好友申请已发送");
  },

  acceptFriendRequest: async (friendUserId) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.acceptFriendRequest(session.token, friendUserId);
    await engine.refreshRoster();
    get().showToast("info", `已接受 ${friendUserId} 的好友申请`);
  },

  rejectFriendRequest: async (friendUserId) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.rejectFriendRequest(session.token, friendUserId);
    await engine.refreshRoster();
    get().showToast("info", "已拒绝好友申请");
  },

  cancelFriendRequest: async (friendUserId) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.cancelFriendRequest(session.token, friendUserId);
    await engine.refreshRoster();
    get().showToast("info", "已撤回好友申请");
  },

  blockUser: async (targetUserId) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.blockUser(session.token, targetUserId);
    await engine.refreshBlacklist();
    get().showToast("info", `已拉黑 ${targetUserId}`);
  },

  unblockUser: async (targetUserId) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.unblockUser(session.token, targetUserId);
    await engine.refreshBlacklist();
    get().showToast("info", `已移出黑名单：${targetUserId}`);
  },

  createGroup: async (groupName, memberUserIds) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    const created = await engine.http.createGroup(session.token, {
      groupName,
      memberUserIds,
    });
    await engine.bootstrapHttp();
    set({ createGroupOpen: false });
    await get().openGroupChat(created.groupId, created.groupName);
    get().showToast("info", `已创建群聊「${created.groupName}」`);
  },

  addGroupMembers: async (groupId, userIds) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.inviteGroupMembers(session.token, groupId, userIds);
    await engine.refreshRoster();
    get().showToast("info", `已邀请 ${userIds.length} 位成员`);
  },

  removeGroupMembers: async (groupId, userIds) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.removeGroupMembers(session.token, groupId, userIds);
    await engine.refreshRoster();
    get().showToast("info", `已移除 ${userIds.length} 位成员`);
  },

  dismissGroup: async (groupId) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.dismissGroup(session.token, groupId);
    engine.markGroupDismissed(groupId);
    await engine.bootstrapHttp();
    const convId = buildGroupConversationId(groupId);
    if (get().activeConversationId === convId) {
      set({ inspectorOpen: false, replyTarget: null });
    }
    get().showToast("info", "群聊已解散");
  },

  getGroupDetail: async (groupId) => {
    const session = get().session;
    if (!session) throw new Error("未登录");
    const engine = ensureEngine(get, set);
    const detail = await engine.http.getGroupDetail(session.token, groupId);
    const nextName = detail?.groupName?.trim();
    if (nextName) {
      const convId = buildGroupConversationId(groupId);
      set((prev) => {
        let convChanged = false;
        const nextConvs = prev.conversations.map((c) => {
          if (c.conversationId === convId && c.title !== nextName) {
            convChanged = true;
            return { ...c, title: nextName };
          }
          return c;
        });
        const hasGroup = prev.roster.groups.some((g) => g.groupId === groupId);
        const nextGroups = hasGroup
          ? prev.roster.groups.map((g) =>
              g.groupId === groupId
                ? { ...g, groupName: nextName, avatarUrl: detail.avatarUrl || g.avatarUrl }
                : g,
            )
          : [
              ...prev.roster.groups,
              {
                groupId,
                groupName: nextName,
                avatarUrl: detail.avatarUrl || "",
              },
            ];
        return {
          ...(convChanged ? { conversations: nextConvs } : {}),
          roster: { ...prev.roster, groups: nextGroups },
        };
      });
    }
    return detail;
  },

  listGroupMembers: async (groupId) => {
    const session = get().session;
    if (!session) return [];
    const engine = ensureEngine(get, set);
    return engine.http.listGroupMembers(session.token, groupId);
  },

  updateGroupInfo: async (groupId, patch) => {
    const session = get().session;
    if (!session) throw new Error("未登录");
    const engine = ensureEngine(get, set);
    const updated = await engine.http.updateGroupInfo(session.token, groupId, patch);
    await engine.bootstrapHttp();
    get().showToast("info", "群资料已更新");
    return updated;
  },

  leaveGroup: async (groupId) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.leaveGroup(session.token, groupId);
    await engine.bootstrapHttp();
    const convId = buildGroupConversationId(groupId);
    if (get().activeConversationId === convId) {
      set({ inspectorOpen: false, replyTarget: null });
    }
    get().showToast("info", "已退出群聊");
  },

  setGroupMemberRole: async (groupId, userId, roleLevel) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.updateGroupMemberRole(session.token, groupId, userId, roleLevel);
    get().showToast("info", roleLevel === 3 ? "已设为管理员" : "已取消管理员");
  },

  muteGroupMember: async (groupId, userId, muteSeconds) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.muteGroupMember(session.token, groupId, userId, muteSeconds);
    get().showToast("info", muteSeconds > 0 ? "已禁言该成员" : "已解除禁言");
  },

  transferGroupOwner: async (groupId, newOwnerUserId) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.transferGroupOwner(session.token, groupId, newOwnerUserId);
    get().showToast("info", `已将群主转让给 ${newOwnerUserId}`);
  },

  updateMyGroupNickname: async (groupId, nickname) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.updateMyGroupNickname(session.token, groupId, nickname);
    get().showToast("info", "群昵称已更新");
  },

  renameGroupBot: async (groupId, botUserId, displayName) => {
    const session = get().session;
    if (!session) return;
    const nextName = displayName.trim();
    if (!nextName) return;
    const engine = ensureEngine(get, set);
    try {
      await engine.http.updateMyBot(session.token, botUserId, { displayName: nextName });
      // 本人托管 Bot 全局改名成功后，顺带清理可能存在的旧群昵称覆盖
      await engine.http
        .updateGroupMemberNickname(session.token, groupId, botUserId, "")
        .catch(() => {});
    } catch {
      await engine.http.updateGroupMemberNickname(session.token, groupId, botUserId, nextName);
    }
    get().showToast("info", `已重命名为 ${nextName}`);
  },

  deleteGroupBot: async (groupId, botUserId) => {
    const session = get().session;
    if (!session) return;
    const cleanId = botUserId.trim();
    if (!cleanId) return;
    const engine = ensureEngine(get, set);
    await engine.http.deleteMyBot(session.token, cleanId);
    if (groupId) {
      await engine.http.removeGroupMembers(session.token, groupId, [cleanId]).catch(() => {});
    }
    get().showToast("info", "已永久删除该 Agent / Bot");
  },

  updateUserReceiveOpt: async (receiveOpt) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.updateUserSettings(session.token, receiveOpt);
    set({ userReceiveOpt: receiveOpt });
    get().showToast("info", "已更新全局消息接收设置");
  },

  updateNickname: async (nickname) => {
    await get().updateProfile!({ nickname });
  },

  updateProfile: async (patch) => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    const updated = await engine.http.updateMyProfile(session.token, patch);
    engine.updateSelfProfile(updated.nickname, updated.avatarUrl);
    const nextSession = {
      ...session,
      nickname: updated.nickname || session.nickname,
      avatarUrl: updated.avatarUrl,
    };
    saveSession(nextSession);
    set({ session: nextSession });
    get().showToast("info", patch.avatarUrl !== undefined && !patch.nickname ? "头像已更新" : "个人资料已更新");
  },

  uploadAvatar: async (file) => {
    const session = get().session;
    if (!session) throw new Error("未登录");
    const engine = ensureEngine(get, set);
    const completed = await engine.http.uploadMediaFile(session.token, file, "AVATAR");
    const mediaId = completed.media?.mediaId;
    if (!mediaId) {
      throw new Error("头像上传未返回媒体标识");
    }
    return `media:${mediaId}`;
  },

  listOnlineDevices: async () => {
    const session = get().session;
    if (!session) return [];
    const engine = ensureEngine(get, set);
    return engine.http.listOnlineDevices(session.token);
  },

  kickoffDevice: async (deviceId) => {
    const session = get().session;
    if (!session || !deviceId.trim()) return;
    const engine = ensureEngine(get, set);
    await engine.http.kickoffDevice(session.token, deviceId.trim());
    get().showToast("info", `已踢下线设备 ${deviceId.trim()}`);
  },

  kickoffAllDevices: async () => {
    const session = get().session;
    if (!session) return;
    const engine = ensureEngine(get, set);
    await engine.http.kickoffAll(session.token, session.userId);
    await get().logout(false);
    set({ forceLogoutNotice: "已触发全端下线，请重新登录" });
  },

  getDiagnostics: () => {
    const engine = ensureEngine(get, set);
    return engine.getDiagnostics();
  },

  getUIDiagnostics: (): UIDiagnostics => {
    const diag = get().getDiagnostics();
    return {
      deviceId: diag.deviceId,
      rows: [
        { label: "WS State", value: diag.connectionState },
        { label: "Latency", value: diag.latencyMs !== null ? `${diag.latencyMs} ms` : "--" },
        { label: "WS Endpoint", value: diag.wsUrl, fullWidth: true },
        { label: "HTTP API", value: diag.apiBaseUrl, fullWidth: true },
        { label: "User ID", value: diag.userId },
        { label: "Device ID", value: diag.deviceId },
        { label: "Conversations", value: String(diag.conversationCount) },
        { label: "Cached Msgs", value: String(diag.cachedMessageCount) },
        { label: "Reconnects", value: String(diag.reconnectAttempts) },
      ],
    };
  },

  searchMessages: async (query: string): Promise<SearchMessageHit[]> => {
    const q = query.trim().toLowerCase();
    if (!q) return [];
    const cached = get().getAllCachedMessages();
    const convMap = new Map(get().conversations.map((c) => [c.conversationId, c]));
    const locale = normalizeAppLocale(get().preferences.locale);
    const selfId = get().session?.userId || "";
    const out: SearchMessageHit[] = [];

    for (const [convId, msgs] of Object.entries(cached)) {
      const conv = convMap.get(convId);
      for (let i = msgs.length - 1; i >= 0; i--) {
        const m = msgs[i];
        if (m.revoked || !m.text) continue;
        const displayText = resolveMessagePreview(m, locale, selfId) || m.text;
        if (m.text.toLowerCase().includes(q) || displayText.toLowerCase().includes(q)) {
          out.push({
            key: `msg-${m.localId}`,
            conversationId: convId,
            title: conv?.title || convId,
            snippet: `${m.senderName || m.senderId}: ${displayText}`,
            timestamp: m.sendTime,
            isGroup: conv?.kind === "group",
          });
          if (out.length >= 30) return out;
        }
      }
    }
    return out;
  },

  getAllCachedMessages: () => {
    const engine = ensureEngine(get, set);
    return engine.getAllCachedMessages();
  },
}));

if (import.meta.hot) {
  import.meta.hot.invalidate();
}
