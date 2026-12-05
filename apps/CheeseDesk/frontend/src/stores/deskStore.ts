import { create } from "zustand";
import {
  AuthService,
  ChatService,
  RosterService,
  WindowService,
  type ChatBatchEvent,
  type ForceLogoutEvent,
  type TypingEvent,
} from "../../bindings/github.com/cheeseim/cheesedesk/internal/service";
import type {
  ConversationRecord,
  MessageRecord,
  RosterSnapshot,
} from "../../bindings/github.com/cheeseim/cheeseim-go-sdk/engine";

const MAX_ACTIVE_WINDOW_MESSAGES = 200;

export type NavTab = "chats" | "contacts" | "groups";

export interface ToastNotice {
  kind: "info" | "warn" | "error";
  text: string;
}

export interface TypingState {
  senderId: string;
  senderLabel: string;
  expiresAt: number;
}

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
  roster: RosterSnapshot;
  searchOpen: boolean;
  releaseWebViewOnClose: boolean;
  toast: ToastNotice | null;
  forceLogoutNotice: string | null;

  hydrateFromBackend: () => Promise<void>;
  setNavTab: (tab: NavTab) => void;
  setSearchOpen: (open: boolean) => void;
  setToast: (toast: ToastNotice | null) => void;
  clearForceLogoutNotice: () => void;

  selectConversation: (conversationId: string) => Promise<void>;
  loadOlderMessages: () => Promise<void>;
  sendText: (conversationId: string, text: string) => Promise<void>;
  revokeMessage: (conversationId: string, serverMsgId: string) => Promise<void>;
  deleteConversation: (conversationId: string) => Promise<void>;
  sendTyping: (conversationId: string, starting: boolean) => Promise<void>;
  reconnect: () => Promise<void>;
  logout: () => Promise<void>;
  refreshRoster: () => Promise<void>;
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
  roster: emptyRoster,
  searchOpen: false,
  releaseWebViewOnClose: true,
  toast: null,
  forceLogoutNotice: null,

  hydrateFromBackend: async () => {
    try {
      const [session, releaseMode] = await Promise.all([
        AuthService.GetSession(),
        WindowService.GetReleaseWebViewOnClose(),
      ]);
      set({
        connectionState: session.state || "logged_out",
        userId: session.userId || "",
        releaseWebViewOnClose: releaseMode,
      });
      if (session.userId && session.state !== "logged_out") {
        const [conversations, roster] = await Promise.all([
          ChatService.ListConversations().catch(() => []),
          RosterService.GetRoster().catch(() => emptyRoster),
        ]);
        set({
          conversations: sortConversations(conversations ?? []),
          roster: normalizeRoster(roster),
        });
      }
    } catch (err) {
      set({ toast: { kind: "error", text: String(err) } });
    }
  },

  setNavTab: (tab) => set({ navTab: tab }),
  setSearchOpen: (open) => set({ searchOpen: open }),
  setToast: (toast) => set({ toast }),
  clearForceLogoutNotice: () => set({ forceLogoutNotice: null }),

  selectConversation: async (conversationId) => {
    const prev = get().activeConversationId;
    if (prev && prev !== conversationId) {
      void ChatService.SendTyping(prev, false).catch(() => {});
    }
    // 切换会话时立即释放旧会话消息数组，确保前端只常驻当前窗口消息。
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
    } catch (err) {
      set({ toast: { kind: "error", text: `删除会话失败: ${String(err)}` } });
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
        roster: emptyRoster,
        searchOpen: false,
      });
    }
  },

  refreshRoster: async () => {
    try {
      const roster = await RosterService.RefreshRoster();
      set({ roster: normalizeRoster(roster) });
    } catch (err) {
      set({ toast: { kind: "error", text: `刷新联系人失败: ${String(err)}` } });
    }
  },

  toggleReleaseWebViewOnClose: async () => {
    const next = !get().releaseWebViewOnClose;
    await WindowService.SetReleaseWebViewOnClose(next);
    set({
      releaseWebViewOnClose: next,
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
      roster: emptyRoster,
      searchOpen: false,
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
