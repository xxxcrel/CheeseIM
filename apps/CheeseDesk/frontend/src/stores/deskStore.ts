import { create } from "zustand";
import {
  AuthService,
  ChatService,
  RosterService,
  SettingsService,
  WindowService,
  type ChatBatchEvent,
  type DiagnosticsInfo,
  type ForceLogoutEvent,
  type TypingEvent,
} from "../../bindings/github.com/cheeseim/cheesedesk/internal/service";
import type { Preferences } from "../../bindings/github.com/cheeseim/cheesedesk/internal/config";
import type {
  ConversationRecord,
  MessageRecord,
  RosterSnapshot,
} from "../../bindings/github.com/cheeseim/cheeseim-go-sdk/engine";

const MAX_ACTIVE_WINDOW_MESSAGES = 200;

export type NavTab = "chats" | "contacts" | "groups" | "settings";

export interface ToastNotice {
  kind: "info" | "warn" | "error";
  text: string;
}

export interface TypingState {
  senderId: string;
  senderLabel: string;
  expiresAt: number;
}

export const defaultPreferences: Preferences = {
  theme: "dark",
  glassIntensity: "standard",
  density: "comfortable",
  fontSize: "md",
  sendKey: "enter",
  soundEnabled: true,
  desktopNotifications: true,
  releaseWebViewOnClose: true,
};

interface DeskState {
  connectionState: string;
  userId: string;
  navTab: NavTab;
  conversations: ConversationRecord[];
  activeConversationId: string;
  activeMessages: MessageRecord[];
  loadingMessages: boolean;
  loadingOlder: boolean;
  hasMoreOlder: boolean;
  typingByConv: Record<string, TypingState>;
  draftsByConv: Record<string, string>;
  roster: RosterSnapshot;
  blacklist: string[];
  userReceiveOpt: number;
  preferences: Preferences;
  diagnostics: DiagnosticsInfo | null;
  searchOpen: boolean;
  inspectorOpen: boolean;
  createGroupOpen: boolean;
  releaseWebViewOnClose: boolean;
  toast: ToastNotice | null;
  forceLogoutNotice: string | null;

  hydrateFromBackend: () => Promise<void>;
  setNavTab: (tab: NavTab) => void;
  setSearchOpen: (open: boolean) => void;
  setInspectorOpen: (open: boolean) => void;
  setCreateGroupOpen: (open: boolean) => void;
  setDraft: (conversationId: string, text: string) => void;
  setToast: (toast: ToastNotice | null) => void;
  clearForceLogoutNotice: () => void;

  selectConversation: (conversationId: string) => Promise<void>;
  loadOlderMessages: () => Promise<void>;
  sendText: (conversationId: string, text: string) => Promise<void>;
  revokeMessage: (conversationId: string, serverMsgId: string) => Promise<void>;
  deleteConversation: (conversationId: string) => Promise<void>;
  setConversationPinned: (conversationId: string, pinned: boolean) => Promise<void>;
  setConversationReceiveOpt: (conversationId: string, receiveOpt: number) => Promise<void>;
  markConversationRead: (conversationId: string) => Promise<void>;
  sendTyping: (conversationId: string, starting: boolean) => Promise<void>;

  reconnect: () => Promise<void>;
  logout: () => Promise<void>;
  refreshRoster: () => Promise<void>;
  refreshBlacklist: () => Promise<void>;
  blockUser: (targetUserId: string) => Promise<void>;
  unblockUser: (targetUserId: string) => Promise<void>;

  createGroup: (groupName: string, memberUserIds: string[]) => Promise<string | null>;
  addGroupMembers: (groupId: string, userIds: string[]) => Promise<void>;
  removeGroupMembers: (groupId: string, userIds: string[]) => Promise<void>;
  dismissGroup: (groupId: string) => Promise<void>;

  savePreferences: (patch: Partial<Preferences>) => Promise<void>;
  refreshUserReceiveOption: () => Promise<void>;
  updateUserReceiveOption: (receiveOpt: number) => Promise<void>;
  updateNickname: (nickname: string) => Promise<void>;
  kickoffAllDevices: () => Promise<void>;
  kickoffDevice: (deviceId: string) => Promise<void>;
  refreshDiagnostics: () => Promise<void>;
  toggleReleaseWebViewOnClose: () => Promise<void>;

  applySessionState: (state: string, userId: string) => void;
  applyChatBatch: (batch: ChatBatchEvent) => void;
  applyTyping: (ev: TypingEvent) => void;
  applyRoster: (roster: RosterSnapshot) => void;
  applyForceLogout: (ev: ForceLogoutEvent) => void;
}

const emptyRoster: RosterSnapshot = {
  friends: [],
  incomingRequests: [],
  outgoingRequests: [],
  groups: [],
};

export function resolveEffectiveTheme(theme?: string): "dark" | "light" {
  if (theme === "light") {
    return "light";
  }
  if (theme === "system") {
    return window.matchMedia?.("(prefers-color-scheme: light)").matches ? "light" : "dark";
  }
  return "dark";
}

export function applyVisualPreferences(prefs: Preferences): void {
  const root = document.documentElement;
  root.setAttribute("data-theme", resolveEffectiveTheme(prefs.theme));
  root.setAttribute("data-glass", prefs.glassIntensity || "standard");
  root.setAttribute("data-font", prefs.fontSize || "md");
}

function playNotificationChime(): void {
  try {
    const AudioCtx = window.AudioContext || (window as unknown as { webkitAudioContext: typeof AudioContext }).webkitAudioContext;
    if (!AudioCtx) return;
    const ctx = new AudioCtx();
    const osc = ctx.createOscillator();
    const gain = ctx.createGain();
    osc.type = "sine";
    osc.frequency.setValueAtTime(880, ctx.currentTime);
    osc.frequency.exponentialRampToValueAtTime(1174.66, ctx.currentTime + 0.08);
    gain.gain.setValueAtTime(0.05, ctx.currentTime);
    gain.gain.exponentialRampToValueAtTime(0.0001, ctx.currentTime + 0.18);
    osc.connect(gain);
    gain.connect(ctx.destination);
    osc.start();
    osc.stop(ctx.currentTime + 0.19);
    window.setTimeout(() => void ctx.close().catch(() => {}), 300);
  } catch {
    // 忽略浏览器静音策略拦截
  }
}

export const useDeskStore = create<DeskState>((set, get) => ({
  connectionState: "logged_out",
  userId: "",
  navTab: "chats",
  conversations: [],
  activeConversationId: "",
  activeMessages: [],
  loadingMessages: false,
  loadingOlder: false,
  hasMoreOlder: true,
  typingByConv: {},
  draftsByConv: {},
  roster: emptyRoster,
  blacklist: [],
  userReceiveOpt: 0,
  preferences: defaultPreferences,
  diagnostics: null,
  searchOpen: false,
  inspectorOpen: false,
  createGroupOpen: false,
  releaseWebViewOnClose: true,
  toast: null,
  forceLogoutNotice: null,

  hydrateFromBackend: async () => {
    try {
      const [session, releaseMode, prefs] = await Promise.all([
        AuthService.GetSession(),
        WindowService.GetReleaseWebViewOnClose(),
        SettingsService.GetPreferences().catch(() => defaultPreferences),
      ]);
      const mergedPrefs: Preferences = { ...defaultPreferences, ...prefs, releaseWebViewOnClose: releaseMode };
      applyVisualPreferences(mergedPrefs);
      set({
        connectionState: session.state || "logged_out",
        userId: session.userId || "",
        releaseWebViewOnClose: releaseMode,
        preferences: mergedPrefs,
      });
      if (session.userId && session.state !== "logged_out") {
        const [conversations, roster, blacklist, receiveOpt, diagnostics] = await Promise.all([
          ChatService.ListConversations().catch(() => []),
          RosterService.GetRoster().catch(() => emptyRoster),
          RosterService.ListBlacklist().catch(() => []),
          SettingsService.GetUserReceiveOption().catch(() => 0),
          SettingsService.GetDiagnostics().catch(() => null),
        ]);
        set({
          conversations: sortConversations(conversations ?? []),
          roster: normalizeRoster(roster),
          blacklist: blacklist ?? [],
          userReceiveOpt: receiveOpt ?? 0,
          diagnostics,
        });
      }
    } catch (err) {
      set({ toast: { kind: "error", text: String(err) } });
    }
  },

  setNavTab: (tab) => set({ navTab: tab }),
  setSearchOpen: (open) => set({ searchOpen: open }),
  setInspectorOpen: (open) => set({ inspectorOpen: open }),
  setCreateGroupOpen: (open) => set({ createGroupOpen: open }),
  setDraft: (conversationId, text) =>
    set((prev) => ({
      draftsByConv: { ...prev.draftsByConv, [conversationId]: text },
    })),
  setToast: (toast) => set({ toast }),
  clearForceLogoutNotice: () => set({ forceLogoutNotice: null }),

  selectConversation: async (conversationId) => {
    const prev = get().activeConversationId;
    if (prev && prev !== conversationId) {
      void ChatService.SendTyping(prev, false).catch(() => {});
    }
    set({
      activeConversationId: conversationId,
      activeMessages: [],
      loadingMessages: true,
      hasMoreOlder: true,
      navTab: "chats",
    });
    if (!conversationId) {
      set({ loadingMessages: false });
      return;
    }
    try {
      const msgs = (await ChatService.OpenConversation(conversationId, 60)) ?? [];
      const trimmed = trimMessageWindow(msgs);
      if (get().activeConversationId !== conversationId) {
        return;
      }
      set({
        activeMessages: trimmed,
        loadingMessages: false,
        hasMoreOlder: trimmed.length >= 40 || (trimmed[0]?.seq ?? 0) > 1,
      });
      const lastSeq = trimmed.reduce((max, item) => (item.seq > max ? item.seq : max), 0);
      if (lastSeq > 0) {
        void ChatService.MarkRead(conversationId, lastSeq).catch(() => {});
      }
    } catch (err) {
      set({
        loadingMessages: false,
        toast: { kind: "error", text: `加载会话失败: ${String(err)}` },
      });
    }
  },

  loadOlderMessages: async () => {
    const { activeConversationId, activeMessages, loadingOlder, hasMoreOlder } = get();
    if (!activeConversationId || loadingOlder || !hasMoreOlder) {
      return;
    }
    const oldestSeq = activeMessages.find((m) => m.seq > 0)?.seq ?? 0;
    if (oldestSeq <= 1) {
      set({ hasMoreOlder: false });
      return;
    }
    set({ loadingOlder: true });
    try {
      const older = (await ChatService.LoadOlderMessages(activeConversationId, oldestSeq, 50)) ?? [];
      if (get().activeConversationId !== activeConversationId) {
        return;
      }
      if (older.length === 0) {
        set({ loadingOlder: false, hasMoreOlder: false });
        return;
      }
      const merged = mergeMessages(older, get().activeMessages);
      set({
        activeMessages: merged.slice(0, MAX_ACTIVE_WINDOW_MESSAGES),
        loadingOlder: false,
        hasMoreOlder: older.length >= 50 && (older[0]?.seq ?? 0) > 1,
      });
    } catch (err) {
      set({
        loadingOlder: false,
        toast: { kind: "error", text: `拉取历史消息失败: ${String(err)}` },
      });
    }
  },

  sendText: async (conversationId, text) => {
    const clean = text.trim();
    if (!conversationId || !clean) {
      return;
    }
    try {
      await ChatService.SendText(conversationId, clean);
      set((prev) => ({
        draftsByConv: { ...prev.draftsByConv, [conversationId]: "" },
      }));
    } catch (err) {
      set({ toast: { kind: "error", text: `发送失败: ${String(err)}` } });
    }
  },

  revokeMessage: async (conversationId, serverMsgId) => {
    if (!conversationId || !serverMsgId) {
      return;
    }
    try {
      await ChatService.RevokeMessage(conversationId, serverMsgId, "user_revoke");
    } catch (err) {
      set({ toast: { kind: "error", text: `撤回失败: ${String(err)}` } });
    }
  },

  deleteConversation: async (conversationId) => {
    try {
      await ChatService.DeleteConversation(conversationId);
      set({ toast: { kind: "info", text: "已移除该会话" } });
    } catch (err) {
      set({ toast: { kind: "error", text: `删除会话失败: ${String(err)}` } });
    }
  },

  setConversationPinned: async (conversationId, pinned) => {
    try {
      await ChatService.SetConversationPinned(conversationId, pinned);
      set((prev) => ({
        conversations: sortConversations(
          prev.conversations.map((c) => (c.conversationId === conversationId ? { ...c, pinned } : c)),
        ),
        toast: { kind: "info", text: pinned ? "会话已置顶" : "已取消置顶" },
      }));
    } catch (err) {
      set({ toast: { kind: "error", text: `置顶操作失败: ${String(err)}` } });
    }
  },

  setConversationReceiveOpt: async (conversationId, receiveOpt) => {
    try {
      await ChatService.SetConversationReceiveOpt(conversationId, receiveOpt);
      set((prev) => ({
        conversations: prev.conversations.map((c) =>
          c.conversationId === conversationId ? { ...c, receiveOpt, notNotify: receiveOpt !== 0 } : c,
        ),
        toast: {
          kind: "info",
          text: receiveOpt === 0 ? "已恢复正常提醒" : receiveOpt === 2 ? "已开启会话免打扰" : "已屏蔽该会话消息",
        },
      }));
    } catch (err) {
      set({ toast: { kind: "error", text: `更新提醒设置失败: ${String(err)}` } });
    }
  },

  markConversationRead: async (conversationId) => {
    const conv = get().conversations.find((c) => c.conversationId === conversationId);
    if (!conv) return;
    const seq = Math.max(conv.serverMaxSeq || 0, conv.syncedMaxSeq || 0);
    try {
      if (seq > 0) {
        await ChatService.MarkRead(conversationId, seq);
      }
      set((state) => ({
        conversations: state.conversations.map((c) =>
          c.conversationId === conversationId ? { ...c, unreadCount: 0 } : c,
        ),
      }));
    } catch (err) {
      set({ toast: { kind: "error", text: `标记已读失败: ${String(err)}` } });
    }
  },

  sendTyping: async (conversationId, starting) => {
    if (!conversationId) {
      return;
    }
    await ChatService.SendTyping(conversationId, starting).catch(() => {});
  },

  reconnect: async () => {
    try {
      await AuthService.Reconnect();
      await get().hydrateFromBackend();
      set({ toast: { kind: "info", text: "已重新连接并完成增量同步" } });
    } catch (err) {
      set({ toast: { kind: "error", text: `重连失败: ${String(err)}` } });
    }
  },

  logout: async () => {
    try {
      await AuthService.Logout();
    } finally {
      set({
        connectionState: "logged_out",
        userId: "",
        conversations: [],
        activeConversationId: "",
        activeMessages: [],
        typingByConv: {},
        draftsByConv: {},
        roster: emptyRoster,
        blacklist: [],
        searchOpen: false,
        inspectorOpen: false,
        createGroupOpen: false,
      });
    }
  },

  refreshRoster: async () => {
    try {
      const [roster, blacklist] = await Promise.all([
        RosterService.RefreshRoster(),
        RosterService.ListBlacklist().catch(() => get().blacklist),
      ]);
      set({ roster: normalizeRoster(roster), blacklist: blacklist ?? [] });
    } catch (err) {
      set({ toast: { kind: "error", text: `刷新联系人失败: ${String(err)}` } });
    }
  },

  refreshBlacklist: async () => {
    try {
      const list = await RosterService.ListBlacklist();
      set({ blacklist: list ?? [] });
    } catch (err) {
      set({ toast: { kind: "error", text: `加载黑名单失败: ${String(err)}` } });
    }
  },

  blockUser: async (targetUserId) => {
    try {
      await RosterService.BlockUser(targetUserId);
      const list = await RosterService.ListBlacklist().catch(() => [...get().blacklist, targetUserId]);
      set({ blacklist: list ?? [], toast: { kind: "info", text: `已将 ${targetUserId} 加入黑名单` } });
    } catch (err) {
      set({ toast: { kind: "error", text: `拉黑失败: ${String(err)}` } });
    }
  },

  unblockUser: async (targetUserId) => {
    try {
      await RosterService.UnblockUser(targetUserId);
      const list = await RosterService.ListBlacklist().catch(() =>
        get().blacklist.filter((id) => id !== targetUserId),
      );
      set({ blacklist: list ?? [], toast: { kind: "info", text: `已将 ${targetUserId} 移出黑名单` } });
    } catch (err) {
      set({ toast: { kind: "error", text: `取消拉黑失败: ${String(err)}` } });
    }
  },

  createGroup: async (groupName, memberUserIds) => {
    try {
      const created = await RosterService.CreateGroup(groupName, memberUserIds);
      const [convs, roster] = await Promise.all([
        ChatService.ListConversations().catch(() => get().conversations),
        RosterService.RefreshRoster().catch(() => get().roster),
      ]);
      const convId = `g:${created.groupId}`;
      const existingMap = new Map((convs ?? []).map((c) => [c.conversationId, c]));
      if (!existingMap.has(convId)) {
        existingMap.set(convId, {
          conversationId: convId,
          title: created.groupName,
          kind: 1,
          lastMessagePreview: "群聊已创建",
          lastMessageTime: Date.now(),
          unreadCount: 0,
          syncedMaxSeq: 0,
          serverMaxSeq: 0,
          peerDeliveredSeq: 0,
          peerReadSeq: 0,
          pinned: false,
          notNotify: false,
          receiveOpt: 0,
        });
      }
      set({
        conversations: sortConversations(Array.from(existingMap.values())),
        roster: normalizeRoster(roster),
        createGroupOpen: false,
        toast: { kind: "info", text: `群聊「${created.groupName}」创建成功` },
      });
      await get().selectConversation(convId);
      return created.groupId;
    } catch (err) {
      set({ toast: { kind: "error", text: `创建群聊失败: ${String(err)}` } });
      return null;
    }
  },

  addGroupMembers: async (groupId, userIds) => {
    try {
      await RosterService.AddGroupMembers(groupId, userIds);
      set({ toast: { kind: "info", text: `已邀请 ${userIds.length} 位成员入群` } });
    } catch (err) {
      set({ toast: { kind: "error", text: `邀请成员失败: ${String(err)}` } });
    }
  },

  removeGroupMembers: async (groupId, userIds) => {
    try {
      await RosterService.RemoveGroupMembers(groupId, userIds);
      set({ toast: { kind: "info", text: `已移除指定成员` } });
    } catch (err) {
      set({ toast: { kind: "error", text: `移除成员失败: ${String(err)}` } });
    }
  },

  dismissGroup: async (groupId) => {
    try {
      await RosterService.DismissGroup(groupId);
      const convId = `g:${groupId}`;
      set((prev) => ({
        conversations: prev.conversations.filter((c) => c.conversationId !== convId),
        activeConversationId: prev.activeConversationId === convId ? "" : prev.activeConversationId,
        activeMessages: prev.activeConversationId === convId ? [] : prev.activeMessages,
        inspectorOpen: false,
        toast: { kind: "info", text: "群聊已解散" },
      }));
      await get().refreshRoster();
    } catch (err) {
      set({ toast: { kind: "error", text: `解散群聊失败: ${String(err)}` } });
    }
  },

  savePreferences: async (patch) => {
    const next: Preferences = { ...get().preferences, ...patch };
    applyVisualPreferences(next);
    set({ preferences: next, releaseWebViewOnClose: next.releaseWebViewOnClose });
    try {
      const saved = await SettingsService.SavePreferences(next);
      set({ preferences: saved, releaseWebViewOnClose: saved.releaseWebViewOnClose });
    } catch (err) {
      set({ toast: { kind: "error", text: `保存偏好失败: ${String(err)}` } });
    }
  },

  refreshUserReceiveOption: async () => {
    try {
      const opt = await SettingsService.GetUserReceiveOption();
      set({ userReceiveOpt: opt });
    } catch {
      // 静默忽略
    }
  },

  updateUserReceiveOption: async (receiveOpt) => {
    try {
      await SettingsService.UpdateUserReceiveOption(receiveOpt);
      set({
        userReceiveOpt: receiveOpt,
        toast: { kind: "info", text: "全局消息接收策略已同步到服务端" },
      });
    } catch (err) {
      set({ toast: { kind: "error", text: `更新全局设置失败: ${String(err)}` } });
    }
  },

  updateNickname: async (nickname) => {
    try {
      await SettingsService.UpdateNickname(nickname);
      set({ toast: { kind: "info", text: `昵称已更新为「${nickname}」` } });
    } catch (err) {
      set({ toast: { kind: "error", text: `修改昵称失败: ${String(err)}` } });
    }
  },

  kickoffAllDevices: async () => {
    try {
      await SettingsService.KickoffAllDevices();
      set({ toast: { kind: "warn", text: "已下发全端强制下线指令" } });
    } catch (err) {
      set({ toast: { kind: "error", text: `全端下线失败: ${String(err)}` } });
    }
  },

  kickoffDevice: async (deviceId) => {
    try {
      await SettingsService.KickoffDevice(deviceId);
      set({ toast: { kind: "info", text: `已踢下线设备 ${deviceId}` } });
    } catch (err) {
      set({ toast: { kind: "error", text: `踢出设备失败: ${String(err)}` } });
    }
  },

  refreshDiagnostics: async () => {
    try {
      const info = await SettingsService.GetDiagnostics();
      set({ diagnostics: info });
    } catch {
      // 忽略
    }
  },

  toggleReleaseWebViewOnClose: async () => {
    const next = !get().releaseWebViewOnClose;
    await get().savePreferences({ releaseWebViewOnClose: next });
    set({
      toast: {
        kind: "info",
        text: next ? "关闭主窗将释放界面内存并驻留托盘" : "关闭主窗将仅隐藏窗口",
      },
    });
  },

  applySessionState: (state, userId) => {
    set((prev) => ({
      connectionState: state || prev.connectionState,
      userId: userId || (state === "logged_out" ? "" : prev.userId),
    }));
    if (state === "connected") {
      void ChatService.ListConversations()
        .then((convs) => set({ conversations: sortConversations(convs ?? []) }))
        .catch(() => {});
    }
  },

  applyChatBatch: (batch) => {
    const { preferences, userReceiveOpt, conversations: prevConvs } = get();
    let shouldChime = false;
    if (batch.messagesByConv && preferences.soundEnabled && userReceiveOpt === 0) {
      const convMap = new Map(prevConvs.map((c) => [c.conversationId, c]));
      for (const [cid, list] of Object.entries(batch.messagesByConv)) {
        const conv = convMap.get(cid);
        if (conv?.notNotify) continue;
        if ((list ?? []).some((m) => !m.self && !m.revoked)) {
          shouldChime = true;
          break;
        }
      }
    }

    set((prev) => {
      let conversations = prev.conversations;
      if (batch.conversations && batch.conversations.length > 0) {
        const map = new Map(conversations.map((c) => [c.conversationId, c]));
        for (const item of batch.conversations) {
          map.set(item.conversationId, item);
        }
        conversations = sortConversations(Array.from(map.values()));
      }
      let activeConversationId = prev.activeConversationId;
      let activeMessages = prev.activeMessages;

      if (batch.removedConversations && batch.removedConversations.length > 0) {
        const removed = new Set(batch.removedConversations);
        conversations = conversations.filter((c) => !removed.has(c.conversationId));
        if (removed.has(activeConversationId)) {
          activeConversationId = "";
          activeMessages = [];
        }
      }

      if (activeConversationId && batch.messagesByConv?.[activeConversationId]) {
        const incoming = batch.messagesByConv[activeConversationId] ?? [];
        activeMessages = trimMessageWindow(mergeMessages(activeMessages, incoming));
      }

      if (activeConversationId && batch.deliveryUpdates?.length) {
        for (const d of batch.deliveryUpdates) {
          if (d.ConversationID !== activeConversationId) continue;
          activeMessages = activeMessages.map((m) =>
            m.self && m.seq > 0 && m.seq <= d.DeliveredSeq && m.deliveryState !== "read"
              ? { ...m, deliveryState: "delivered" }
              : m,
          );
        }
      }

      if (activeConversationId && batch.readUpdates?.length) {
        for (const r of batch.readUpdates) {
          if (r.ConversationID !== activeConversationId || r.ReaderID === prev.userId) continue;
          activeMessages = activeMessages.map((m) =>
            m.self && m.seq > 0 && m.seq <= r.ReadSeq ? { ...m, deliveryState: "read" } : m,
          );
        }
      }

      return {
        conversations,
        activeConversationId,
        activeMessages,
      };
    });

    if (shouldChime) {
      playNotificationChime();
    }

    const activeId = get().activeConversationId;
    const incomingForActive = activeId ? batch.messagesByConv?.[activeId] : undefined;
    if (activeId && incomingForActive && incomingForActive.length > 0) {
      const maxSeq = incomingForActive.reduce((max, m) => (m.seq > max ? m.seq : max), 0);
      if (maxSeq > 0) {
        void ChatService.MarkRead(activeId, maxSeq).catch(() => {});
      }
    }
  },

  applyTyping: (ev) => {
    set((prev) => {
      const next = { ...prev.typingByConv };
      if (ev.cleared || !ev.senderId) {
        delete next[ev.conversationId];
      } else {
        next[ev.conversationId] = {
          senderId: ev.senderId,
          senderLabel: ev.senderLabel || ev.senderId,
          expiresAt: ev.expiresAt || Date.now() + 4000,
        };
      }
      return { typingByConv: next };
    });
  },

  applyRoster: (roster) => set({ roster: normalizeRoster(roster) }),

  applyForceLogout: (ev) => {
    set({
      connectionState: "logged_out",
      userId: "",
      conversations: [],
      activeConversationId: "",
      activeMessages: [],
      typingByConv: {},
      draftsByConv: {},
      roster: emptyRoster,
      blacklist: [],
      searchOpen: false,
      inspectorOpen: false,
      createGroupOpen: false,
      forceLogoutNotice: `账号已在其他设备下线（原因: ${ev.reason || "forced_logout"}），本地历史库已安全保留。`,
    });
  },
}));

function normalizeRoster(roster?: RosterSnapshot | null): RosterSnapshot {
  return {
    friends: roster?.friends ?? [],
    incomingRequests: roster?.incomingRequests ?? [],
    outgoingRequests: roster?.outgoingRequests ?? [],
    groups: roster?.groups ?? [],
  };
}

function sortConversations(items: ConversationRecord[]): ConversationRecord[] {
  return [...items].sort((a, b) => {
    if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
    if (a.lastMessageTime !== b.lastMessageTime) return b.lastMessageTime - a.lastMessageTime;
    return a.conversationId.localeCompare(b.conversationId);
  });
}

function messageKey(m: MessageRecord): string {
  if (m.serverMsgId) return `s:${m.serverMsgId}`;
  if (m.clientMsgId) return `c:${m.clientMsgId}`;
  if (m.seq > 0) return `q:${m.seq}`;
  return `i:${m.id}:${m.sendTime}`;
}

function mergeMessages(existing: MessageRecord[], incoming: MessageRecord[]): MessageRecord[] {
  const result = [...existing];
  for (const msg of incoming) {
    const idx = result.findIndex(
      (item) =>
        (msg.serverMsgId && item.serverMsgId === msg.serverMsgId) ||
        (msg.clientMsgId && item.clientMsgId === msg.clientMsgId) ||
        (msg.seq > 0 && item.seq === msg.seq) ||
        messageKey(item) === messageKey(msg),
    );
    if (idx >= 0) {
      result[idx] = { ...result[idx], ...msg };
    } else {
      result.push(msg);
    }
  }
  result.sort((a, b) => {
    if (a.seq > 0 && b.seq > 0 && a.seq !== b.seq) return a.seq - b.seq;
    if (a.sendTime !== b.sendTime) return a.sendTime - b.sendTime;
    return a.id.localeCompare(b.id);
  });
  return result;
}

function trimMessageWindow(messages: MessageRecord[]): MessageRecord[] {
  if (messages.length <= MAX_ACTIVE_WINDOW_MESSAGES) {
    return messages;
  }
  return messages.slice(messages.length - MAX_ACTIVE_WINDOW_MESSAGES);
}

export function directConversationId(userA: string, userB: string): string {
  return userA <= userB ? `s:${userA}:${userB}` : `s:${userB}:${userA}`;
}

export function avatarGradient(seed: string): string {
  const palettes = [
    "from-amber-400 to-orange-500",
    "from-sky-400 to-indigo-500",
    "from-emerald-400 to-teal-500",
    "from-rose-400 to-pink-500",
    "from-violet-400 to-purple-500",
    "from-cyan-400 to-blue-500",
  ];
  let hash = 0;
  for (let i = 0; i < seed.length; i++) {
    hash = (hash * 31 + seed.charCodeAt(i)) >>> 0;
  }
  return palettes[hash % palettes.length];
}
