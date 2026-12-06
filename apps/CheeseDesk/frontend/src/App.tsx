import React, { useEffect, useMemo } from "react";
import { Events } from "@wailsio/runtime";
import {
  LogOut,
  MessageSquare,
  Moon,
  Plus,
  RefreshCw,
  Search,
  Settings,
  Sun,
  UserCheck,
  Users,
  Wifi,
  WifiOff,
} from "lucide-react";
import * as DeskEvents from "../bindings/events";
import {
  WindowService,
  type AppErrorEvent,
  type ChatBatchEvent,
  type ForceLogoutEvent,
  type NativeActionEvent,
  type SessionStateEvent,
  type TypingEvent,
} from "../bindings/github.com/cheeseim/cheesedesk/internal/service";
import type { RosterSnapshot } from "../bindings/github.com/cheeseim/cheeseim-go-sdk/engine";
import { ChatPane } from "./components/ChatPane";
import { ConversationList } from "./components/ConversationList";
import { CreateGroupModal } from "./components/CreateGroupModal";
import { LoginView } from "./components/LoginView";
import { SearchModal } from "./components/SearchModal";
import { SettingsPane } from "./components/SettingsPane";
import { SocialPane } from "./components/SocialPane";
import {
  applyVisualPreferences,
  avatarGradient,
  resolveEffectiveTheme,
  useDeskStore,
} from "./stores/deskStore";

function parsePopoutConversationId(): string | null {
  const hash = window.location.hash || "";
  const match = hash.match(/^#\/popout\/(.+)$/);
  return match ? decodeURIComponent(match[1]) : null;
}

export const App: React.FC = () => {
  const popoutConvId = useMemo(() => parsePopoutConversationId(), []);

  const connectionState = useDeskStore((s) => s.connectionState);
  const userId = useDeskStore((s) => s.userId);
  const navTab = useDeskStore((s) => s.navTab);
  const conversations = useDeskStore((s) => s.conversations);
  const incomingCount = useDeskStore((s) => (s.roster.incomingRequests ?? []).length);
  const preferences = useDeskStore((s) => s.preferences);
  const toast = useDeskStore((s) => s.toast);

  const hydrateFromBackend = useDeskStore((s) => s.hydrateFromBackend);
  const selectConversation = useDeskStore((s) => s.selectConversation);
  const setNavTab = useDeskStore((s) => s.setNavTab);
  const setSearchOpen = useDeskStore((s) => s.setSearchOpen);
  const setInspectorOpen = useDeskStore((s) => s.setInspectorOpen);
  const setCreateGroupOpen = useDeskStore((s) => s.setCreateGroupOpen);
  const setToast = useDeskStore((s) => s.setToast);
  const savePreferences = useDeskStore((s) => s.savePreferences);
  const setConversationPinned = useDeskStore((s) => s.setConversationPinned);
  const setConversationReceiveOpt = useDeskStore((s) => s.setConversationReceiveOpt);
  const markConversationRead = useDeskStore((s) => s.markConversationRead);
  const deleteConversation = useDeskStore((s) => s.deleteConversation);
  const revokeMessage = useDeskStore((s) => s.revokeMessage);
  const reconnect = useDeskStore((s) => s.reconnect);
  const logout = useDeskStore((s) => s.logout);

  const applySessionState = useDeskStore((s) => s.applySessionState);
  const applyChatBatch = useDeskStore((s) => s.applyChatBatch);
  const applyTyping = useDeskStore((s) => s.applyTyping);
  const applyRoster = useDeskStore((s) => s.applyRoster);
  const applyForceLogout = useDeskStore((s) => s.applyForceLogout);

  const totalUnread = useMemo(
    () =>
      conversations.reduce(
        (sum, c) => sum + (c.notNotify || c.receiveOpt === 2 ? 0 : Math.max(0, c.unreadCount)),
        0,
      ),
    [conversations],
  );

  useEffect(() => {
    void hydrateFromBackend().then(() => {
      if (popoutConvId) {
        void selectConversation(popoutConvId);
      }
    });
  }, [hydrateFromBackend, popoutConvId, selectConversation]);

  // 跟随系统明暗变化
  useEffect(() => {
    applyVisualPreferences(preferences);
    if (preferences.theme !== "system") return;
    const mql = window.matchMedia?.("(prefers-color-scheme: light)");
    if (!mql) return;
    const onChange = () => applyVisualPreferences(preferences);
    mql.addEventListener?.("change", onChange);
    return () => mql.removeEventListener?.("change", onChange);
  }, [preferences]);

  // 实时同步未读数到原生 macOS Dock 图标角标
  useEffect(() => {
    const badge = connectionState === "logged_out" || !userId ? 0 : totalUnread;
    void WindowService.SetDockBadge(badge).catch(() => {});
  }, [connectionState, totalUnread, userId]);

  useEffect(() => {
    const offs = [
      Events.On(DeskEvents.SessionState, (ev: { data: SessionStateEvent }) => {
        if (ev?.data) applySessionState(ev.data.state, ev.data.userId);
      }),
      Events.On(DeskEvents.ChatBatchUpdate, (ev: { data: ChatBatchEvent }) => {
        if (ev?.data) applyChatBatch(ev.data);
      }),
      Events.On(DeskEvents.ChatTyping, (ev: { data: TypingEvent }) => {
        if (ev?.data) applyTyping(ev.data);
      }),
      Events.On(DeskEvents.RosterUpdated, (ev: { data: RosterSnapshot }) => {
        if (ev?.data) applyRoster(ev.data);
      }),
      Events.On(DeskEvents.SessionForceLogout, (ev: { data: ForceLogoutEvent }) => {
        if (ev?.data) applyForceLogout(ev.data);
      }),
      Events.On(DeskEvents.AppError, (ev: { data: AppErrorEvent }) => {
        if (ev?.data?.message) {
          setToast({ kind: "error", text: ev.data.message });
        }
      }),
      Events.On(DeskEvents.DeskNativeAction, (ev: { data: NativeActionEvent }) => {
        const act = ev?.data;
        if (!act) return;
        switch (act.action) {
          case "open_settings":
            setNavTab("settings");
            break;
          case "open_search":
            setSearchOpen(true);
            break;
          case "open_create_group":
            setCreateGroupOpen(true);
            break;
          case "toggle_inspector":
            setInspectorOpen(!useDeskStore.getState().inspectorOpen);
            break;
          case "toggle_theme": {
            const eff = resolveEffectiveTheme(useDeskStore.getState().preferences.theme);
            void savePreferences({ theme: eff === "light" ? "dark" : "light" });
            break;
          }
          case "switch_tab":
            if (act.payload === "chats" || act.payload === "contacts" || act.payload === "groups" || act.payload === "settings") {
              setNavTab(act.payload);
            }
            break;
          case "reconnect":
            void reconnect();
            break;
          case "open_conversation":
            if (act.payload) void selectConversation(act.payload);
            break;
          case "mark_read":
            if (act.payload) void markConversationRead(act.payload);
            break;
          case "toggle_pin":
            if (act.payload) void setConversationPinned(act.payload, act.extra === "true");
            break;
          case "set_receive_opt":
            if (act.payload) void setConversationReceiveOpt(act.payload, Number(act.extra || 0));
            break;
          case "delete_conversation":
            if (act.payload) {
              const targetConvId = act.payload;
              void WindowService.ConfirmAction(
                "删除会话",
                `确定从列表移除「${act.extra || targetConvId}」吗？服务端历史消息仍会保留。`,
                "删除",
                "取消",
                true,
              ).then((ok) => {
                if (ok) void deleteConversation(targetConvId);
              });
            }
            break;
          case "revoke_message":
            if (act.payload && act.extra) void revokeMessage(act.payload, act.extra);
            break;
          case "toast_info":
            if (act.payload) setToast({ kind: "info", text: act.payload });
            break;
        }
      }),
    ];
    return () => {
      offs.forEach((off) => off());
    };
  }, [
    applyChatBatch,
    applyForceLogout,
    applyRoster,
    applySessionState,
    applyTyping,
    deleteConversation,
    markConversationRead,
    reconnect,
    revokeMessage,
    savePreferences,
    selectConversation,
    setConversationPinned,
    setConversationReceiveOpt,
    setCreateGroupOpen,
    setInspectorOpen,
    setNavTab,
    setSearchOpen,
    setToast,
  ]);

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
        e.preventDefault();
        setSearchOpen(true);
      } else if ((e.metaKey || e.ctrlKey) && e.key === ",") {
        e.preventDefault();
        setNavTab("settings");
      } else if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "i") {
        e.preventDefault();
        setInspectorOpen(!useDeskStore.getState().inspectorOpen);
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [setInspectorOpen, setNavTab, setSearchOpen]);

  useEffect(() => {
    if (!toast) return;
    const timer = window.setTimeout(() => setToast(null), 3200);
    return () => window.clearTimeout(timer);
  }, [toast, setToast]);

  if (connectionState === "logged_out" || !userId) {
    return <LoginView />;
  }

  if (popoutConvId) {
    return (
      <div className="h-full w-full flex flex-col lg-canvas p-2.5 pt-0 gap-2 select-none">
        <div className="h-[42px] pl-[78px] pr-3 wails-drag shrink-0 flex items-center justify-between">
          <span className="text-[11px] font-medium lg-text-2 truncate">独立会话 · {popoutConvId}</span>
        </div>
        <div className="flex-1 min-h-0 flex">
          <ChatPane popoutMode />
        </div>
      </div>
    );
  }

  const effectiveTheme = resolveEffectiveTheme(preferences.theme);
  const isLight = effectiveTheme === "light";

  const handleConfirmLogout = () => {
    void WindowService.ConfirmAction(
      "退出当前账号",
      `确定退出账号 ${userId} 并吊销当前设备 IM Token 吗？`,
      "退出登录",
      "取消",
      false,
    ).then((ok) => {
      if (ok) void logout();
    });
  };

  return (
    <div className="h-full w-full flex flex-col lg-canvas select-none">
      {/* 顶部隐形拖拽标题栏（精准对齐 macOS 红绿灯垂直中线） */}
      <header className="h-[46px] pl-[84px] pr-3 shrink-0 flex items-center justify-between wails-drag">
        <div className="flex items-center gap-2.5 text-xs min-w-0">
          <span className="font-semibold tracking-tight lg-text-1">CheeseDesk</span>
          <span className="lg-text-3 opacity-60">/</span>
          <span className="font-mono text-[11px] lg-text-2 truncate">{userId}</span>
          <ConnectionBadge state={connectionState} onReconnect={() => void reconnect()} />
        </div>

        <div className="flex items-center gap-1.5 wails-nodrag">
          <button
            type="button"
            onClick={() => setSearchOpen(true)}
            className="h-7 px-2.5 rounded-full lg-pill text-[11px] flex items-center gap-1.5"
            title="Spotlight 全局历史搜索 (⌘K)"
          >
            <Search className="h-3 w-3" />
            <span className="hidden sm:inline">搜索</span>
            <kbd className="font-mono text-[10px] opacity-65">⌘K</kbd>
          </button>

          <button
            type="button"
            onClick={() => setCreateGroupOpen(true)}
            className="h-7 px-2.5 rounded-full lg-pill text-[11px] flex items-center gap-1"
            title="发起群聊 (⌘N)"
          >
            <Plus className="h-3.5 w-3.5" />
            <span className="hidden md:inline">新建群聊</span>
          </button>

          <button
            type="button"
            onClick={() => void savePreferences({ theme: isLight ? "dark" : "light" })}
            className="h-7 w-7 rounded-full lg-pill flex items-center justify-center"
            title={isLight ? "切换深色玻璃 (⇧⌘T)" : "切换浅色玻璃 (⇧⌘T)"}
          >
            {isLight ? <Moon className="h-3.5 w-3.5" /> : <Sun className="h-3.5 w-3.5" />}
          </button>
        </div>
      </header>

      {/* 悬浮 Liquid Glass 主工作区 */}
      <div className="flex-1 min-h-0 flex gap-2.5 px-2.5 pb-2.5 overflow-hidden">
        {/* 左侧悬浮液态玻璃导航栏 */}
        <nav className="w-[62px] shrink-0 rounded-[22px] lg-panel py-3 flex flex-col items-center justify-between">
          <div className="flex flex-col items-center gap-2">
            {/* 用户头像 */}
            <button
              type="button"
              onClick={() => setNavTab("settings")}
              title={`当前账号: ${userId}`}
              className="relative mb-1.5 group"
            >
              <div
                className={`h-10 w-10 rounded-[14px] bg-gradient-to-br ${avatarGradient(userId)} text-white text-xs font-bold flex items-center justify-center shadow-md transition group-hover:scale-[1.04]`}
              >
                {userId.slice(-2)}
              </div>
              <span
                style={{ borderColor: "var(--lg-dot-ring)" }}
                className={`absolute -bottom-0.5 -right-0.5 h-3 w-3 rounded-full border-2 ${
                  connectionState === "connected"
                    ? "bg-emerald-400"
                    : connectionState === "connecting" || connectionState === "syncing"
                      ? "bg-amber-400"
                      : "bg-rose-400"
                }`}
              />
            </button>

            <NavButton
              active={navTab === "chats"}
              onClick={() => setNavTab("chats")}
              title="消息会话 (⌘1)"
              badge={totalUnread}
              icon={<MessageSquare className="h-[19px] w-[19px]" />}
            />
            <NavButton
              active={navTab === "contacts"}
              onClick={() => setNavTab("contacts")}
              title="联系人与黑名单 (⌘2)"
              badge={incomingCount}
              icon={<UserCheck className="h-[19px] w-[19px]" />}
            />
            <NavButton
              active={navTab === "groups"}
              onClick={() => setNavTab("groups")}
              title="我的群组 (⌘3)"
              icon={<Users className="h-[19px] w-[19px]" />}
            />
          </div>

          <div className="flex flex-col items-center gap-1.5">
            <NavButton
              active={navTab === "settings"}
              onClick={() => setNavTab("settings")}
              title="桌面设置 (⌘,)"
              icon={<Settings className="h-[19px] w-[19px]" />}
            />
            <button
              type="button"
              onClick={handleConfirmLogout}
              title="退出登录"
              className="h-10 w-10 rounded-2xl flex items-center justify-center lg-text-3 hover:bg-rose-500/15 hover:text-rose-500 transition"
            >
              <LogOut className="h-4 w-4" />
            </button>
          </div>
        </nav>

        {/* 主内容区域 */}
        {navTab === "chats" ? (
          <div className="flex-1 min-w-0 flex gap-2.5 overflow-hidden">
            <ConversationList />
            <ChatPane />
          </div>
        ) : navTab === "settings" ? (
          <SettingsPane />
        ) : (
          <SocialPane mode={navTab} />
        )}
      </div>

      <SearchModal />
      <CreateGroupModal />

      {toast && (
        <div
          className={`fixed bottom-5 right-5 z-50 max-w-sm rounded-2xl px-4 py-2.5 text-xs font-medium lg-modal flex items-center gap-2 ${
            toast.kind === "error"
              ? "lg-badge-danger"
              : toast.kind === "warn"
                ? "lg-badge-warn"
                : "lg-text-1"
          }`}
        >
          {toast.text}
        </div>
      )}
    </div>
  );
};

const NavButton: React.FC<{
  active: boolean;
  onClick: () => void;
  title: string;
  badge?: number;
  icon: React.ReactNode;
}> = ({ active, onClick, title, badge, icon }) => (
  <button
    type="button"
    onClick={onClick}
    title={title}
    className={`relative h-10 w-10 rounded-[14px] flex items-center justify-center transition ${
      active ? "lg-pill-active" : "lg-text-3 lg-row-hover hover:opacity-100"
    }`}
  >
    {icon}
    {badge && badge > 0 ? (
      <span className="absolute -top-1 -right-1 min-w-[17px] h-[17px] px-1 rounded-full bg-rose-500 text-white text-[10px] font-bold flex items-center justify-center shadow-sm">
        {badge > 99 ? "99+" : badge}
      </span>
    ) : null}
  </button>
);

const ConnectionBadge: React.FC<{ state: string; onReconnect: () => void }> = ({ state, onReconnect }) => {
  if (state === "connected") {
    return (
      <span className="px-2 py-0.5 rounded-full lg-badge-success text-[11px] font-medium flex items-center gap-1 shrink-0">
        <Wifi className="h-3 w-3" /> 已连接
      </span>
    );
  }
  if (state === "connecting" || state === "syncing") {
    return (
      <span className="px-2 py-0.5 rounded-full lg-badge-warn text-[11px] font-medium flex items-center gap-1 shrink-0">
        <RefreshCw className="h-3 w-3 animate-spin" /> {state === "syncing" ? "同步中" : "连接中"}
      </span>
    );
  }
  return (
    <button
      type="button"
      onClick={onReconnect}
      className="wails-nodrag px-2 py-0.5 rounded-full lg-btn-danger text-[11px] font-medium flex items-center gap-1 shrink-0"
    >
      <WifiOff className="h-3 w-3" /> 已断开 · 点击重连
    </button>
  );
};

export default App;
