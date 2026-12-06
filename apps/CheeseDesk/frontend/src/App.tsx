import React, { useEffect, useMemo } from "react";
import { Events } from "@wailsio/runtime";
import {
  Cpu,
  LogOut,
  MessageSquare,
  RefreshCw,
  Search,
  UserCheck,
  Users,
  Wifi,
  WifiOff,
} from "lucide-react";
import * as DeskEvents from "../bindings/events";
import type {
  AppErrorEvent,
  ChatBatchEvent,
  ForceLogoutEvent,
  SessionStateEvent,
  TypingEvent,
} from "../bindings/github.com/cheeseim/cheesedesk/internal/service";
import type { RosterSnapshot } from "../bindings/github.com/cheeseim/cheeseim-go-sdk/engine";
import { ChatPane } from "./components/ChatPane";
import { ConversationList } from "./components/ConversationList";
import { LoginView } from "./components/LoginView";
import { SearchModal } from "./components/SearchModal";
import { SocialPane } from "./components/SocialPane";
import { useDeskStore } from "./stores/deskStore";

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
  const incomingCount = useDeskStore((s) => (s.roster.incomingRequests ?? []).length);
  const releaseWebViewOnClose = useDeskStore((s) => s.releaseWebViewOnClose);
  const toast = useDeskStore((s) => s.toast);

  const hydrateFromBackend = useDeskStore((s) => s.hydrateFromBackend);
  const selectConversation = useDeskStore((s) => s.selectConversation);
  const setNavTab = useDeskStore((s) => s.setNavTab);
  const setSearchOpen = useDeskStore((s) => s.setSearchOpen);
  const setToast = useDeskStore((s) => s.setToast);
  const reconnect = useDeskStore((s) => s.reconnect);
  const logout = useDeskStore((s) => s.logout);
  const toggleReleaseWebViewOnClose = useDeskStore((s) => s.toggleReleaseWebViewOnClose);

  const applySessionState = useDeskStore((s) => s.applySessionState);
  const applyChatBatch = useDeskStore((s) => s.applyChatBatch);
  const applyTyping = useDeskStore((s) => s.applyTyping);
  const applyRoster = useDeskStore((s) => s.applyRoster);
  const applyForceLogout = useDeskStore((s) => s.applyForceLogout);

  useEffect(() => {
    void hydrateFromBackend().then(() => {
      if (popoutConvId) {
        void selectConversation(popoutConvId);
      }
    });
  }, [hydrateFromBackend, popoutConvId, selectConversation]);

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
    ];
    return () => {
      offs.forEach((off) => off());
    };
  }, [applyChatBatch, applyForceLogout, applyRoster, applySessionState, applyTyping, setToast]);

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
        e.preventDefault();
        setSearchOpen(true);
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [setSearchOpen]);

  useEffect(() => {
    if (!toast) return;
    const timer = window.setTimeout(() => setToast(null), 3500);
    return () => window.clearTimeout(timer);
  }, [toast, setToast]);

  if (connectionState === "logged_out" || !userId) {
    return <LoginView />;
  }

  if (popoutConvId) {
    return (
      <div className="h-full w-full flex flex-col bg-slate-950/90 text-slate-100">
        <div className="h-9 wails-drag shrink-0 border-b border-white/5 flex items-center justify-center">
          <span className="text-[11px] font-mono text-slate-400">独立会话窗 · {popoutConvId}</span>
        </div>
        <ChatPane popoutMode />
      </div>
    );
  }

  return (
    <div className="h-full w-full flex flex-col bg-slate-950/85 text-slate-100 select-none">
      {/* 顶部标题栏（兼容 macOS 隐藏嵌入式红绿灯） */}
      <header className="h-10 pl-20 pr-3 shrink-0 border-b border-white/10 bg-slate-900/75 flex items-center justify-between wails-drag">
        <div className="flex items-center gap-2.5 text-xs">
          <span className="font-semibold tracking-tight text-slate-100">CheeseDesk</span>
          <span className="text-slate-600">·</span>
          <span className="font-mono text-slate-400">{userId}</span>
          <ConnectionBadge state={connectionState} onReconnect={() => void reconnect()} />
        </div>

        <div className="flex items-center gap-1.5 wails-nodrag">
          <button
            type="button"
            onClick={() => setSearchOpen(true)}
            className="px-2 py-1 rounded-lg hover:bg-white/10 text-xs text-slate-400 hover:text-slate-100 flex items-center gap-1 transition"
            title="本地 SQLite 全文搜索 (⌘K)"
          >
            <Search className="h-3.5 w-3.5" />
            <span className="hidden sm:inline">搜索</span>
          </button>

          <button
            type="button"
            onClick={() => void toggleReleaseWebViewOnClose()}
            className={`px-2 py-1 rounded-lg text-[11px] flex items-center gap-1 border transition ${
              releaseWebViewOnClose
                ? "border-emerald-500/30 bg-emerald-500/10 text-emerald-300"
                : "border-white/10 bg-white/5 text-slate-400"
            }`}
            title="关闭主窗时销毁 WebView 释放内存，Go 引擎继续驻留托盘保活 TCP"
          >
            <Cpu className="h-3 w-3" />
            {releaseWebViewOnClose ? "托盘省内存" : "隐藏窗口"}
          </button>

          <button
            type="button"
            onClick={() => void logout()}
            className="p-1.5 rounded-lg hover:bg-rose-500/20 text-slate-400 hover:text-rose-300 transition"
            title="退出登录"
          >
            <LogOut className="h-3.5 w-3.5" />
          </button>
        </div>
      </header>

      {/* 三栏桌面主工作区 */}
      <div className="flex-1 min-h-0 flex">
        <nav className="w-14 shrink-0 border-r border-white/10 bg-slate-950/90 py-3 flex flex-col items-center gap-2">
          <NavButton
            active={navTab === "chats"}
            onClick={() => setNavTab("chats")}
            title="消息会话"
            icon={<MessageSquare className="h-5 w-5" />}
          />
          <NavButton
            active={navTab === "contacts"}
            onClick={() => setNavTab("contacts")}
            title="好友与申请"
            badge={incomingCount}
            icon={<UserCheck className="h-5 w-5" />}
          />
          <NavButton
            active={navTab === "groups"}
            onClick={() => setNavTab("groups")}
            title="群组"
            icon={<Users className="h-5 w-5" />}
          />
        </nav>

        {navTab === "chats" ? (
          <>
            <ConversationList />
            <ChatPane />
          </>
        ) : (
          <SocialPane mode={navTab} />
        )}
      </div>

      <SearchModal />

      {toast && (
        <div
          className={`fixed bottom-4 right-4 z-50 max-w-sm rounded-xl px-3.5 py-2 text-xs shadow-xl border backdrop-blur-md ${
            toast.kind === "error"
              ? "bg-rose-950/90 border-rose-500/40 text-rose-100"
              : "bg-slate-900/95 border-white/15 text-slate-100"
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
    className={`relative h-10 w-10 rounded-xl flex items-center justify-center transition ${
      active
        ? "bg-amber-400/15 text-amber-300 border border-amber-400/30"
        : "text-slate-400 hover:text-slate-100 hover:bg-white/5"
    }`}
  >
    {icon}
    {badge && badge > 0 ? (
      <span className="absolute -top-1 -right-1 min-w-[16px] h-4 px-1 rounded-full bg-rose-500 text-white text-[10px] font-bold flex items-center justify-center">
        {badge > 99 ? "99+" : badge}
      </span>
    ) : null}
  </button>
);

const ConnectionBadge: React.FC<{ state: string; onReconnect: () => void }> = ({ state, onReconnect }) => {
  if (state === "connected") {
    return (
      <span className="px-2 py-0.5 rounded-full bg-emerald-500/15 border border-emerald-500/30 text-emerald-300 text-[11px] flex items-center gap-1">
        <Wifi className="h-3 w-3" /> 已连接
      </span>
    );
  }
  if (state === "connecting" || state === "syncing") {
    return (
      <span className="px-2 py-0.5 rounded-full bg-amber-500/15 border border-amber-500/30 text-amber-300 text-[11px] flex items-center gap-1">
        <RefreshCw className="h-3 w-3 animate-spin" /> {state === "syncing" ? "同步中" : "连接中"}
      </span>
    );
  }
  return (
    <button
      type="button"
      onClick={onReconnect}
      className="wails-nodrag px-2 py-0.5 rounded-full bg-rose-500/15 border border-rose-500/30 text-rose-300 hover:bg-rose-500/25 text-[11px] flex items-center gap-1 transition"
    >
      <WifiOff className="h-3 w-3" /> 已断开 · 点击重连
    </button>
  );
};

export default App;
