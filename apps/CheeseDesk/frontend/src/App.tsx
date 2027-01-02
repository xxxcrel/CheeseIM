import React, { useEffect, useMemo } from "react";
import { Events } from "@wailsio/runtime";
import { AlertCircle, CheckCircle2, Info, RefreshCw, WifiOff } from "lucide-react";
import {
  AddFriendModal,
  ChatPane,
  ContactsPane,
  ConversationInspector,
  ConversationList,
  CreateGroupModal,
  formatErrorDisplay,
  IMStoreProvider,
  LoginView,
  NavRail,
  normalizeAppLocale,
  ReceiveOption,
  SearchModal,
  SettingsPane,
  type IMPlatformConfig,
} from "@cheeseim/ui";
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
import {
  applyVisualPreferences,
  resolveEffectiveTheme,
  useDeskStore,
} from "./stores/deskStore";
import { AppIconSettingsSection } from "./components/AppIconSettingsSection";

function parsePopoutConversationId(): string | null {
  const hash = window.location.hash || "";
  const match = hash.match(/^#\/popout\/(.+)$/);
  return match ? decodeURIComponent(match[1]) : null;
}

/**
 * CheeseDesk 跨平台桌面端（macOS / Windows / Linux Wails v3）主应用壳层：
 * 复用 @cheeseim/ui 全部视觉令牌与业务视图，保留满屏原生窗口、独立会话小窗与 Wails 系统事件绑定。
 */
export const App: React.FC = () => {
  const popoutConvId = useMemo(() => parsePopoutConversationId(), []);

  const session = useDeskStore((s) => s.session);
  const connectionState = useDeskStore((s) => s.connectionState);
  const navTab = useDeskStore((s) => s.navTab);
  const conversations = useDeskStore((s) => s.conversations);
  const preferences = useDeskStore((s) => s.preferences);
  const toast = useDeskStore((s) => s.toast);

  const hydrateFromBackend = useDeskStore((s) => s.hydrateFromBackend);
  const selectConversation = useDeskStore((s) => s.selectConversation);
  const syncActiveConversationRead = useDeskStore((s) => s.syncActiveConversationRead);
  const setNavTab = useDeskStore((s) => s.setNavTab);
  const setSearchOpen = useDeskStore((s) => s.setSearchOpen);
  const setInspectorOpen = useDeskStore((s) => s.setInspectorOpen);
  const setCreateGroupOpen = useDeskStore((s) => s.setCreateGroupOpen);
  const setAddFriendOpen = useDeskStore((s) => s.setAddFriendOpen);
  const showToast = useDeskStore((s) => s.showToast);
  const showErrorToast = useDeskStore((s) => s.showErrorToast);
  const clearToast = useDeskStore((s) => s.clearToast);
  const updatePreferences = useDeskStore((s) => s.updatePreferences);
  const setConversationPinned = useDeskStore((s) => s.setConversationPinned);
  const setConversationReceiveOpt = useDeskStore((s) => s.setConversationReceiveOpt);
  const markConversationRead = useDeskStore((s) => s.markConversationRead);
  const deleteConversation = useDeskStore((s) => s.deleteConversation);
  const revokeMessage = useDeskStore((s) => s.revokeMessage);
  const reconnect = useDeskStore((s) => s.reconnect);

  const applySessionState = useDeskStore((s) => s.applySessionState);
  const applyChatBatch = useDeskStore((s) => s.applyChatBatch);
  const applyTyping = useDeskStore((s) => s.applyTyping);
  const applyRoster = useDeskStore((s) => s.applyRoster);
  const applyForceLogout = useDeskStore((s) => s.applyForceLogout);

  const totalUnread = useMemo(
    () =>
      conversations.reduce(
        (sum, c) =>
          sum + (c.receiveOpt !== ReceiveOption.RECEIVE ? 0 : Math.max(0, c.unreadCount)),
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

  // 窗口回到前台或聚焦时补发当前会话已读水位
  useEffect(() => {
    const triggerReadSync = () => {
      if (document.visibilityState === "visible") {
        void syncActiveConversationRead();
      }
    };
    window.addEventListener("focus", triggerReadSync);
    document.addEventListener("visibilitychange", triggerReadSync);
    return () => {
      window.removeEventListener("focus", triggerReadSync);
      document.removeEventListener("visibilitychange", triggerReadSync);
    };
  }, [syncActiveConversationRead]);

  // 跟随系统明暗变化
  useEffect(() => {
    applyVisualPreferences(preferences);
    if (preferences.theme !== "system") return;
    const mql = window.matchMedia?.("(prefers-color-scheme: dark)");
    if (!mql) return;
    const onChange = () => applyVisualPreferences(preferences);
    mql.addEventListener?.("change", onChange);
    return () => mql.removeEventListener?.("change", onChange);
  }, [preferences]);

  // 实时同步未读数到系统任务栏/托盘角标
  useEffect(() => {
    const badge = !session ? 0 : totalUnread;
    void WindowService.SetDockBadge(badge).catch(() => {});
  }, [session, totalUnread]);

  // 订阅 Go Core Wails 事件与原生菜单/右键动作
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
        if (ev?.data && (ev.data.message || ev.data.code || ev.data.kind)) {
          showErrorToast?.(ev.data);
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
            void updatePreferences({ theme: eff === "light" ? "dark" : "light" });
            break;
          }
          case "switch_tab":
            if (act.payload === "chats" || act.payload === "contacts" || act.payload === "settings") {
              setNavTab(act.payload);
            } else if (act.payload === "groups") {
              setNavTab("contacts");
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
            if (act.payload) showToast("info", act.payload);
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
    selectConversation,
    setConversationPinned,
    setConversationReceiveOpt,
    setCreateGroupOpen,
    setInspectorOpen,
    setNavTab,
    setSearchOpen,
    showErrorToast,
    showToast,
    updatePreferences,
  ]);

  // 桌面快捷键：Cmd/Ctrl+K 搜索，Cmd/Ctrl+, 设置，Cmd/Ctrl+I 详情抽屉，Esc 关闭弹窗
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
        e.preventDefault();
        if (useDeskStore.getState().session) {
          setSearchOpen(!useDeskStore.getState().searchOpen);
        }
      } else if ((e.metaKey || e.ctrlKey) && e.key === ",") {
        e.preventDefault();
        if (useDeskStore.getState().session) {
          setNavTab("settings");
        }
      } else if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "i") {
        e.preventDefault();
        if (useDeskStore.getState().session) {
          setInspectorOpen(!useDeskStore.getState().inspectorOpen);
        }
      } else if (e.key === "Escape") {
        if (useDeskStore.getState().searchOpen) setSearchOpen(false);
        if (useDeskStore.getState().createGroupOpen) setCreateGroupOpen(false);
        if (useDeskStore.getState().addFriendOpen) setAddFriendOpen(false);
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [setAddFriendOpen, setCreateGroupOpen, setInspectorOpen, setNavTab, setSearchOpen]);

  const isMacDesktop = useMemo(
    () =>
      typeof navigator !== "undefined" &&
      /mac/i.test(navigator.platform || navigator.userAgent),
    [],
  );

  const deskPlatform = useMemo<IMPlatformConfig>(
    () => ({
      brandName: "CheeseDesk",
      variant: "desktop",
      endpointMode: "desktop",
      allowTokenLogin: true,
      showDesktopNotificationsToggle: true,
      showReleaseWebViewToggle: true,
      allowPopoutWindow: !popoutConvId,
      immersiveMacTitlebar: isMacDesktop,
      renderAppearanceExtra: () => <AppIconSettingsSection />,
      onOpenPopout: (conversationId, title) => {
        void WindowService.OpenPopoutConversation(conversationId, title).catch((err) => {
          showToast("error", `打开独立窗口失败: ${String(err)}`);
        });
      },
      rememberPhoneStorageKey: "cheesedesk.last_phone.v1",
    }),
    [isMacDesktop, popoutConvId, showToast],
  );

  const showOfflineBanner =
    connectionState === "disconnected" || connectionState === "reconnecting";
  const locale = normalizeAppLocale(preferences.locale);
  const isEn = locale === "en-US";
  const toastText = toast?.error ? formatErrorDisplay(locale, toast.error) : toast?.text;

  return (
    <IMStoreProvider store={useDeskStore} platform={deskPlatform}>
      {!session ? (
        <LoginView />
      ) : popoutConvId ? (
        <div className="desk-shell">
          <div className="desk-shell-body">
            <ChatPane popoutMode />
          </div>
        </div>
      ) : (
        <div className="desk-shell">
          <div className="desk-shell-body">
            <NavRail />

            <div className="flex-1 min-w-0 h-full flex flex-col overflow-hidden">
              {showOfflineBanner && (
                <div
                  role="status"
                  className="h-9 px-4 shrink-0 flex items-center justify-between gap-3 text-xs font-medium wails-drag"
                  style={{
                    background:
                      connectionState === "reconnecting"
                        ? "var(--status-warn-bg)"
                        : "var(--status-danger-bg)",
                    color:
                      connectionState === "reconnecting"
                        ? "var(--status-warn)"
                        : "var(--status-danger)",
                    borderBottom: "1px solid var(--border-hairline)",
                  }}
                >
                  <span className="flex items-center gap-2">
                    <WifiOff size={14} />
                    {connectionState === "reconnecting"
                      ? isEn
                        ? "Reconnecting to realtime TCP gateway..."
                        : "实时 TCP 网关正在重连..."
                      : isEn
                        ? "Realtime TCP gateway disconnected. Sending and live delivery are unavailable."
                        : "实时 TCP 网关已断开，消息发送与即时送达暂不可用"}
                  </span>
                  <button
                    type="button"
                    onClick={() => void reconnect()}
                    className="inline-flex items-center gap-1 px-2.5 py-1 rounded-[6px] text-xs font-medium cursor-pointer border-0"
                    style={{
                      background: "var(--bg-canvas)",
                      color: "var(--ink-primary)",
                      boxShadow: "var(--shadow-subtle)",
                    }}
                  >
                    <RefreshCw size={12} />
                    {isEn ? "Reconnect" : "立即重连"}
                  </button>
                </div>
              )}

              <div className="flex-1 min-h-0 flex overflow-hidden">
                {(navTab === "chats" || navTab === "agents") && (
                  <>
                    <ConversationList />
                    <ChatPane />
                    <ConversationInspector />
                  </>
                )}

                {navTab === "contacts" && <ContactsPane />}
                {navTab === "settings" && <SettingsPane />}
              </div>
            </div>
          </div>

          <SearchModal />
          <CreateGroupModal />
          <AddFriendModal />

          {toast && (
            <div className="fixed top-6 inset-x-0 z-50 flex justify-center pointer-events-none px-4">
              <div
                role="alert"
                onClick={clearToast}
                className="pointer-events-auto animate-toast-in px-3.5 py-2.5 rounded-[10px] text-[13px] font-medium cursor-pointer flex items-center gap-2"
                style={{
                  background:
                    toast.kind === "error"
                      ? "var(--status-danger-bg)"
                      : toast.kind === "warn"
                        ? "var(--status-warn-bg)"
                        : "var(--bg-elevated)",
                  color:
                    toast.kind === "error"
                      ? "var(--status-danger)"
                      : toast.kind === "warn"
                        ? "var(--status-warn)"
                        : "var(--ink-primary)",
                  border: "1px solid var(--border-hairline)",
                  boxShadow: "var(--shadow-modal)",
                }}
              >
                {toast.kind === "error" ? (
                  <AlertCircle size={15} />
                ) : toast.kind === "warn" ? (
                  <Info size={15} />
                ) : (
                  <CheckCircle2 size={15} style={{ color: "var(--status-ok)" }} />
                )}
                <span>{toastText}</span>
              </div>
            </div>
          )}
        </div>
      )}
    </IMStoreProvider>
  );
};

export default App;
