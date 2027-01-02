import { useEffect, useMemo } from "react";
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
  SearchModal,
  SettingsPane,
  StageBackdrop,
  type IMPlatformConfig,
} from "@cheeseim/ui";
import { DynamicIslandPill } from "./components/DynamicIslandPill";
import { decodeImTokenClaims } from "@cheeseim/sdk";
import { resolveEffectiveTheme, useWebStore } from "./store/webStore";

export function App() {
  const init = useWebStore((s) => s.init);
  const session = useWebStore((s) => s.session);
  const navTab = useWebStore((s) => s.navTab);
  const preferences = useWebStore((s) => s.preferences);
  const wallpaper = preferences.wallpaper;
  const effectiveTheme = resolveEffectiveTheme(preferences.theme);
  const connectionState = useWebStore((s) => s.connectionState);
  const reconnectAttempts = useWebStore((s) => s.reconnectAttempts);
  const reconnect = useWebStore((s) => s.reconnect);
  const setSearchOpen = useWebStore((s) => s.setSearchOpen);
  const setCreateGroupOpen = useWebStore((s) => s.setCreateGroupOpen);
  const setAddFriendOpen = useWebStore((s) => s.setAddFriendOpen);
  const syncActiveConversationRead = useWebStore((s) => s.syncActiveConversationRead);
  const toast = useWebStore((s) => s.toast);
  const clearToast = useWebStore((s) => s.clearToast);

  useEffect(() => {
    void init();
  }, [init]);

  // 页面回到前台或窗口重新获得焦点时，补发当前聊天窗口的已读水位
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

  // 全局快捷键：Cmd/Ctrl + K 打开 Spotlight 搜索，Esc 关闭弹窗
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
        e.preventDefault();
        if (useWebStore.getState().session) {
          setSearchOpen(!useWebStore.getState().searchOpen);
        }
      } else if (e.key === "Escape") {
        if (useWebStore.getState().searchOpen) setSearchOpen(false);
        if (useWebStore.getState().createGroupOpen) setCreateGroupOpen(false);
        if (useWebStore.getState().addFriendOpen) setAddFriendOpen(false);
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [setSearchOpen, setCreateGroupOpen, setAddFriendOpen]);

  const webPlatform = useMemo<IMPlatformConfig>(
    () => ({
      brandName: "CheeseWeb",
      variant: "web",
      endpointMode: "web",
      allowTokenLogin: true,
      rememberPhoneStorageKey: "cheeseweb.last_phone.v1",
      decodeTokenPreview: (cleanToken) => {
        try {
          const claims = decodeImTokenClaims(cleanToken);
          return {
            ok: true,
            summary: `sub=${claims.sub} · did=${claims.did || "-"}`,
          };
        } catch (e) {
          return {
            ok: false,
            message: e instanceof Error ? e.message : "Token 格式无效",
          };
        }
      },
    }),
    [],
  );

  const showOfflineBanner =
    connectionState === "disconnected" || connectionState === "reconnecting";
  const locale = normalizeAppLocale(preferences.locale);
  const isEn = locale === "en-US";
  const toastText = toast?.error ? formatErrorDisplay(locale, toast.error) : toast?.text;

  return (
    <IMStoreProvider store={useWebStore} platform={webPlatform}>
      {!session ? (
        <LoginView />
      ) : (
        <div className="web-stage">
          <StageBackdrop wallpaper={wallpaper} effectiveTheme={effectiveTheme} />
          <DynamicIslandPill />
          <div className="web-shell">
            {showOfflineBanner && (
              <div
                role="status"
                className="h-9 px-4 shrink-0 flex items-center justify-between gap-3 text-xs font-medium"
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
                      ? `Realtime gateway interrupted. Reconnecting (attempt ${Math.max(1, reconnectAttempts)})...`
                      : `实时网关连接中断，正在第 ${Math.max(1, reconnectAttempts)} 次自动重连...`
                    : isEn
                      ? "Realtime gateway disconnected. Message sending and live delivery are unavailable."
                      : "实时网关已断开，消息发送与即时送达暂不可用"}
                </span>
                <button
                  type="button"
                  onClick={reconnect}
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

            <div className="web-shell-body">
              <NavRail />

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

          <SearchModal />
          <CreateGroupModal />
          <AddFriendModal />

          {toast && (
            <div className="fixed top-16 inset-x-0 z-50 flex justify-center pointer-events-none px-4">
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
}
