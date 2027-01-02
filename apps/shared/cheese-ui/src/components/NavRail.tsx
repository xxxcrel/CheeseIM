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
import {
  AdaptiveButtonGroup,
  AdaptiveSegmentedControl,
  useLiquidGlassEnabled,
  type AdaptiveActionItem,
} from "./ui/glass/AdaptiveControls";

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
  const liquidGlass = useLiquidGlassEnabled();

  const utilityItems: AdaptiveActionItem[] = [
    ...(connectionState !== "connected"
      ? [
          {
            key: "reconnect",
            ariaLabel: "重新连接网关",
            title: `网关${statusLabel}，点击立即重连`,
            icon: <RefreshCw size={17} style={{ color: statusColor }} />,
            onClick: () => void reconnect(),
          },
        ]
      : []),
    {
      key: "theme",
      ariaLabel: effectiveTheme === "dark" ? "切换到浅色模式" : "切换到深色模式",
      title: effectiveTheme === "dark" ? "切换到浅色模式" : "切换到深色模式",
      icon: effectiveTheme === "dark" ? <Sun size={17} /> : <Moon size={17} />,
      onClick: () =>
        void updatePreferences({ theme: effectiveTheme === "dark" ? "light" : "dark" }),
    },
    {
      key: "settings",
      ariaLabel: "设置",
      title: "设置",
      active: settingsActive,
      icon: <Settings size={18} strokeWidth={settingsActive ? 2.1 : 1.75} />,
      onClick: () => setNavTab("settings"),
    },
  ];

  return (
    <aside
      aria-label="主导航"
      className={`${
        immersiveMac ? "w-[88px] pt-[56px] pb-4 wails-drag" : "w-[60px] pt-3 pb-4"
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
          src={session?.avatarUrl}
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
      <nav className="flex-1 flex flex-col items-center gap-2 w-full px-1">
        {liquidGlass ? (
          <AdaptiveSegmentedControl<NavTab>
            ariaLabel="主导航切换"
            orientation="vertical"
            size="md"
            value={navTab === "chats" || navTab === "contacts" ? navTab : null}
            onValueChange={setNavTab}
            highlightClassName={
              effectiveTheme === "dark"
                ? "bg-[#f5b800]/16 border border-[#f5b800]/42"
                : "bg-[#f5b800]/18 border border-[#b45309]/35 shadow-xs"
            }
            glassClassName={
              effectiveTheme === "dark"
                ? "bg-[#14141a] border border-white/10 p-1 [&_button]:!w-10 [&_button]:!h-10 [&_button]:!px-0 [&_button_svg]:!size-[19px] [&_button]:!text-white/65 [&_button:hover]:!text-white [&_button[aria-checked=true]]:!text-[#fde047]"
                : "bg-[#e5e8ef] border border-slate-900/10 p-1 [&_button]:!w-10 [&_button]:!h-10 [&_button]:!px-0 [&_button_svg]:!size-[19px] [&_button]:!text-slate-600 [&_button:hover]:!text-slate-900 [&_button[aria-checked=true]]:!text-[#b45309]"
            }
            options={primaryItems.map((item) => {
              const Icon = item.icon;
              const active = navTab === item.id;
              return {
                value: item.id,
                label: "",
                ariaLabel: item.label,
                icon: (
                  <span className="relative inline-flex items-center justify-center" title={item.label}>
                    <Icon size={20} strokeWidth={active ? 2.1 : 1.8} />
                    {item.badge !== undefined && item.badge > 0 && (
                      <span
                        className="absolute -top-2 -right-2.5 min-w-[16px] h-[16px] px-1 rounded-full text-[10px] font-semibold flex items-center justify-center tabular-nums"
                        style={{
                          background: "var(--unread-badge-bg)",
                          color: "var(--unread-badge-ink)",
                          border: "1.5px solid var(--bg-rail)",
                        }}
                      >
                        {item.badge > 99 ? "99+" : item.badge}
                      </span>
                    )}
                  </span>
                ),
              };
            })}
          />
        ) : (
          primaryItems.map((item) => {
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
                      background: "var(--unread-badge-bg)",
                      color: "var(--unread-badge-ink)",
                      border: "1.5px solid var(--bg-rail)",
                    }}
                  >
                    {item.badge > 99 ? "99+" : item.badge}
                  </span>
                )}
              </button>
            );
          })
        )}
      </nav>

      {/* 底部工具区：重连、主题切换与设置（置底） */}
      <AdaptiveButtonGroup
        ariaLabel="导航工具区"
        orientation="vertical"
        glassTone="auto"
        glassSize="lg"
        glassSwellScale={0.3}
        items={utilityItems}
      />
    </aside>
  );
}
