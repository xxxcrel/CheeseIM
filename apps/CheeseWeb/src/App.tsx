import { useEffect } from "react";
import { ChatPane } from "./components/ChatPane";
import { ContactsPane } from "./components/ContactsPane";
import { ConversationInspector } from "./components/ConversationInspector";
import { ConversationList } from "./components/ConversationList";
import { CreateGroupModal } from "./components/CreateGroupModal";
import { LoginView } from "./components/LoginView";
import { NavRail } from "./components/NavRail";
import { SearchModal } from "./components/SearchModal";
import { SettingsPane } from "./components/SettingsPane";
import { useWebStore } from "./store/webStore";

export function App() {
  const init = useWebStore((s) => s.init);
  const session = useWebStore((s) => s.session);
  const navTab = useWebStore((s) => s.navTab);
  const wallpaper = useWebStore((s) => s.preferences.wallpaper);
  const setSearchOpen = useWebStore((s) => s.setSearchOpen);
  const setCreateGroupOpen = useWebStore((s) => s.setCreateGroupOpen);
  const toast = useWebStore((s) => s.toast);
  const clearToast = useWebStore((s) => s.clearToast);

  useEffect(() => {
    void init();
  }, [init]);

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
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [setSearchOpen, setCreateGroupOpen]);

  if (!session) {
    return <LoginView />;
  }

  return (
    <div className={`web-stage ${wallpaper === "mist" ? "web-stage--mist" : ""}`}>
      <div className="web-shell">
        <NavRail />

        {navTab === "chats" && (
          <>
            <ConversationList />
            <ChatPane />
            <ConversationInspector />
          </>
        )}

        {navTab === "contacts" && <ContactsPane mode="contacts" />}
        {navTab === "groups" && <ContactsPane mode="groups" />}
        {navTab === "settings" && <SettingsPane />}
      </div>

      <SearchModal />
      <CreateGroupModal />

      {toast && (
        <div
          onClick={clearToast}
          className="fixed bottom-4 right-4 z-50 px-3.5 py-2 rounded-[7px] text-xs font-medium cursor-pointer"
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
          {toast.text}
        </div>
      )}
    </div>
  );
}
