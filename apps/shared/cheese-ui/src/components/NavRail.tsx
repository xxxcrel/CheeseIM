import {
  MessageSquare,
  Moon,
  RefreshCw,
  Settings,
  Sun,
  Users,
} from "lucide-react";
import { useIMPlatform, useIMStore } from "../context/IMStoreContext";
import { resolveEffectiveTheme } from "../utils/format";
import { FriendRequestStatus, type NavTab } from "../types/im";
import { Avatar } from "./ui/Avatar";

export function NavRail() {
  const platform = useIMPlatform();
  const session = useIMStore((s) => s.session);
  const navTab = useIMStore((s) => s.navTab);
  const setNavTab = useIMStore((s) => s.setNavTab);
  const conversations = useIMStore((s) => s.conversations);
  const incomingRequests = useIMStore((s) => s.roster.incomingRequests);
  const connectionState = useIMStore((s) => s.connectionState);
  const reconnect = useIMStore((s) => s.reconnect);
  const preferences = useIMStore((s) => s.preferences);
  const updatePreferences = useIMStore((s) => s.updatePreferences);

  const totalUnread = conversations.reduce((acc, c) => acc + (c.unreadCount || 0), 0);
  const pendingRequests = incomingRequests.filter(
    (r) => r.status === FriendRequestStatus.PENDING,
  ).length;
  const effectiveTheme = resolveEffectiveTheme(preferences.theme);

  const primaryItems: Array<{ id: NavTab; label: string; icon: typeof MessageSquare; badge?: number }> = [
    { id: "chats", label: "消息", icon: MessageSquare, badge: totalUnread },
    { id: "contacts", label: "通讯录", icon: Users, badge: pendingRequests },
  ];

  const statusColor =
    connectionState === "connected"
      ? "#34d399"
      : connectionState === "connecting" ||
          connectionState === "authenticating" ||
          connectionState === "reconnecting"
        ? "#fbbf24"
        : "#f87171";

  const statusLabel =
    connectionState === "connected"
      ? "在线"
      : connectionState === "reconnecting"
        ? "重连中"
        : connectionState === "connecting" || connectionState === "authenticating"
          ? "连接中"
          : "离线";

  const settingsActive = navTab === "settings";
  const immersiveMac = Boolean(platform.immersiveMacTitlebar);

  return (
    <aside
      aria-label="主导航"
      className={`${
        immersiveMac ? "w-[88px] pt-[56px] pb-4 wails-drag" : "w-[60px] py-4"
      } shrink-0 h-full flex flex-col items-center select-none`}
      style={{
        background: "var(--bg-rail)",
        borderRight: "1px solid var(--rail-border)",
      }}
    >
      {/* 当前用户头像 + 在线状态角标 */}
      <button
        type="button"
        onClick={() => setNavTab("settings")}
        aria-label={`当前账号 ${session?.nickname || session?.userId || ""}，状态：${statusLabel}`}
        title={`${session?.nickname || session?.userId || ""} · ${statusLabel}`}
        className="relative mb-5 p-0 border-0 bg-transparent cursor-pointer transition-transform active:scale-95"
      >
        <Avatar
          seed={session?.userId || "me"}
          label={session?.nickname || session?.userId || "U"}
          size="lg"
        />
        <span
          className="absolute -bottom-0.5 -right-0.5 w-3 h-3 rounded-full"
          style={{
            background: statusColor,
            border: "2px solid var(--bg-rail)",
          }}
        />
      </button>

      {/* 顶部主导航：消息 & 通讯录 */}
      <nav className="flex-1 flex flex-col items-center gap-2 w-full px-2">
        {primaryItems.map((item) => {
          const Icon = item.icon;
          const active = navTab === item.id;
          return (
            <button
              key={item.id}
              type="button"
              onClick={() => setNavTab(item.id)}
              aria-label={item.label}
              aria-current={active ? "page" : undefined}
              title={item.label}
              className={`rail-nav-btn ${active ? "rail-nav-btn--active" : ""}`}
            >
              <Icon size={18} strokeWidth={active ? 2.1 : 1.75} />
              {item.badge !== undefined && item.badge > 0 && (
                <span
                  className="absolute -top-0.5 -right-0.5 min-w-[17px] h-[17px] px-1 rounded-full text-[10px] font-semibold flex items-center justify-center tabular-nums"
                  style={{
                    background: "var(--accent)",
                    color: "#ffffff",
                    border: "1.5px solid var(--bg-rail)",
                  }}
                >
                  {item.badge > 99 ? "99+" : item.badge}
                </span>
              )}
            </button>
          );
        })}
      </nav>

      {/* 底部工具区：重连、主题切换与设置（置底） */}
      <div className="flex flex-col items-center gap-2">
        {connectionState !== "connected" && (
          <button
            type="button"
            onClick={reconnect}
            aria-label="重新连接网关"
            title={`网关${statusLabel}，点击立即重连`}
            className="rail-nav-btn"
            style={{ color: statusColor }}
          >
            <RefreshCw size={17} />
          </button>
        )}

        <button
          type="button"
          aria-label={effectiveTheme === "dark" ? "切换到浅色模式" : "切换到深色模式"}
          title={effectiveTheme === "dark" ? "切换到浅色模式" : "切换到深色模式"}
          onClick={() => updatePreferences({ theme: effectiveTheme === "dark" ? "light" : "dark" })}
          className="rail-nav-btn"
        >
          {effectiveTheme === "dark" ? <Sun size={17} /> : <Moon size={17} />}
        </button>

        <button
          type="button"
          onClick={() => setNavTab("settings")}
          aria-label="设置"
          aria-current={settingsActive ? "page" : undefined}
          title="设置"
          className={`rail-nav-btn ${settingsActive ? "rail-nav-btn--active" : ""}`}
        >
          <Settings size={18} strokeWidth={settingsActive ? 2.1 : 1.75} />
        </button>
      </div>
    </aside>
  );
}
