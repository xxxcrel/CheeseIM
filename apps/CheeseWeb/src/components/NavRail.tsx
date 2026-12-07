import {
  MessageSquare,
  Moon,
  RefreshCw,
  Settings,
  Sun,
  Users,
  UsersRound,
} from "lucide-react";
import { resolveEffectiveTheme, useWebStore } from "../store/webStore";
import { FriendRequestStatus, type NavTab } from "../types/im";
import { getInitials } from "../utils/format";

export function NavRail() {
  const session = useWebStore((s) => s.session);
  const navTab = useWebStore((s) => s.navTab);
  const setNavTab = useWebStore((s) => s.setNavTab);
  const conversations = useWebStore((s) => s.conversations);
  const incomingRequests = useWebStore((s) => s.roster.incomingRequests);
  const connectionState = useWebStore((s) => s.connectionState);
  const reconnect = useWebStore((s) => s.reconnect);
  const preferences = useWebStore((s) => s.preferences);
  const updatePreferences = useWebStore((s) => s.updatePreferences);

  const totalUnread = conversations.reduce((acc, c) => acc + (c.unreadCount || 0), 0);
  const pendingRequests = incomingRequests.filter(
    (r) => r.status === FriendRequestStatus.PENDING,
  ).length;
  const effectiveTheme = resolveEffectiveTheme(preferences.theme);

  const items: Array<{ id: NavTab; label: string; icon: typeof MessageSquare; badge?: number }> = [
    { id: "chats", label: "消息", icon: MessageSquare, badge: totalUnread },
    { id: "contacts", label: "联系人", icon: Users, badge: pendingRequests },
    { id: "groups", label: "群组", icon: UsersRound },
    { id: "settings", label: "设置", icon: Settings },
  ];

  const statusColor =
    connectionState === "connected"
      ? "var(--status-ok)"
      : connectionState === "connecting" ||
          connectionState === "authenticating" ||
          connectionState === "reconnecting"
        ? "var(--status-warn)"
        : "var(--status-danger)";

  const statusLabel =
    connectionState === "connected"
      ? "在线"
      : connectionState === "reconnecting"
        ? "重连中"
        : connectionState === "connecting" || connectionState === "authenticating"
          ? "连接中"
          : "离线";

  return (
    <aside
      className="w-[56px] shrink-0 h-full flex flex-col items-center py-3 select-none"
      style={{
        background: "var(--bg-rail)",
        borderRight: "1px solid var(--border-hairline)",
      }}
    >
      {/* 当前用户头像 */}
      <div
        className="w-8 h-8 rounded-[7px] flex items-center justify-center text-xs font-semibold mb-4"
        style={{ background: "var(--ink-primary)", color: "var(--bg-canvas)" }}
        title={`${session?.nickname || session?.userId || ""} (${session?.userId || ""})`}
      >
        {getInitials(session?.nickname || session?.userId || "U")}
      </div>

      {/* 主导航 */}
      <nav className="flex-1 flex flex-col items-center gap-1.5">
        {items.map((item) => {
          const Icon = item.icon;
          const active = navTab === item.id;
          return (
            <button
              key={item.id}
              type="button"
              onClick={() => setNavTab(item.id)}
              title={item.label}
              className="relative w-9 h-9 rounded-[7px] flex items-center justify-center cursor-pointer border-0 transition-colors"
              style={{
                background: active ? "var(--accent-soft)" : "transparent",
                color: active ? "var(--accent)" : "var(--ink-secondary)",
              }}
            >
              <Icon size={18} strokeWidth={active ? 2 : 1.75} />
              {item.badge !== undefined && item.badge > 0 && (
                <span
                  className="absolute -top-0.5 -right-0.5 min-w-[16px] h-4 px-1 rounded-full text-[10px] font-semibold flex items-center justify-center tabular-nums"
                  style={{ background: "var(--accent)", color: "var(--ink-on-accent)" }}
                >
                  {item.badge > 99 ? "99+" : item.badge}
                </span>
              )}
            </button>
          );
        })}
      </nav>

      {/* 底部状态与主题 */}
      <div className="flex flex-col items-center gap-2">
        <button
          type="button"
          onClick={() => {
            if (connectionState !== "connected") reconnect();
          }}
          title={`网关状态：${statusLabel}${connectionState !== "connected" ? "（点击重连）" : ""}`}
          className="w-9 h-7 rounded-[6px] flex flex-col items-center justify-center gap-0.5 cursor-pointer border-0 bg-transparent"
          style={{ color: "var(--ink-secondary)" }}
        >
          <span
            className="w-2 h-2 rounded-full"
            style={{ background: statusColor }}
          />
          {connectionState === "disconnected" && <RefreshCw size={10} />}
        </button>

        <button
          type="button"
          className="editorial-icon-btn"
          title={effectiveTheme === "dark" ? "切换到浅色模式" : "切换到深色模式"}
          onClick={() => updatePreferences({ theme: effectiveTheme === "dark" ? "light" : "dark" })}
        >
          {effectiveTheme === "dark" ? <Sun size={16} /> : <Moon size={16} />}
        </button>
      </div>
    </aside>
  );
}
