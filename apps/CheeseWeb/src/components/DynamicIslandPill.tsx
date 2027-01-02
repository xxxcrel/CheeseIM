import { Bell, Image, Moon, RefreshCw, Sparkles, Sun, WifiOff } from "lucide-react";
import { AdaptiveGlassLayer } from "@cheeseim/ui";
import { resolveEffectiveTheme, useWebStore } from "../store/webStore";
import { FriendRequestStatus } from "../types/im";
import { getWallpaperPreset, nextWallpaperMode } from "../utils/wallpapers";

/**
 * 桌面顶部灵动状态胶囊：
 * 悬浮在主工作台上方，实时展示网关连接状态、RTT 延迟、待处理好友申请与背景快捷轮换。
 */
export function DynamicIslandPill() {
  const connectionState = useWebStore((s) => s.connectionState);
  const latencyMs = useWebStore((s) => s.latencyMs);
  const reconnectAttempts = useWebStore((s) => s.reconnectAttempts);
  const reconnect = useWebStore((s) => s.reconnect);
  const incomingRequests = useWebStore((s) => s.roster.incomingRequests);
  const setNavTab = useWebStore((s) => s.setNavTab);
  const preferences = useWebStore((s) => s.preferences);
  const updatePreferences = useWebStore((s) => s.updatePreferences);

  const pendingRequests = incomingRequests.filter(
    (r) => r.status === FriendRequestStatus.PENDING,
  ).length;
  const effectiveTheme = resolveEffectiveTheme(preferences.theme);
  const preset = getWallpaperPreset(preferences.wallpaper);

  const isConnected = connectionState === "connected";
  const isReconnecting =
    connectionState === "reconnecting" ||
    connectionState === "connecting" ||
    connectionState === "authenticating";

  const isLiquidGlass = Boolean(preferences.liquidGlass);
  const isDynamicWallpaper = preferences.wallpaper.startsWith("dyn-");
  const isLightGlass = isLiquidGlass && effectiveTheme === "light" && !preset.isDarkSurface;

  return (
    <div className="island-pill-host" aria-label="状态灵动胶囊">
      <div
        className={`island-pill ${
          isLiquidGlass
            ? isLightGlass
              ? "island-pill--glass island-pill--glass-light"
              : "island-pill--glass island-pill--glass-dark"
            : ""
        }`}
        data-theme={isLightGlass ? "light" : "dark"}
        data-glass-host={isLiquidGlass ? "" : undefined}
      >
        {isLiquidGlass && (
          <AdaptiveGlassLayer
            material="clear"
            tint={isLightGlass ? 0.78 : 0.68}
            live={isDynamicWallpaper}
            pull={false}
            optics={
              isLightGlass
                ? { tintColor: "#ffffff", borderColor: "#ffffff", borderAlpha: 0.55 }
                : { tintColor: "#0c0e14" }
            }
          />
        )}
        {/* 实时连接状态与延迟 */}
        <div className="flex items-center gap-2 pr-2">
          <span
            className={`w-2 h-2 rounded-full shrink-0 ${isReconnecting ? "animate-pulse" : ""}`}
            style={{
              background: isConnected
                ? "var(--status-ok)"
                : isReconnecting
                  ? "var(--status-warn)"
                  : "var(--status-danger)",
              boxShadow: isConnected
                ? "0 0 8px color-mix(in srgb, var(--status-ok) 55%, transparent)"
                : "none",
            }}
          />
          <span className="island-brand text-[13px] font-semibold tracking-tight">
            CheeseIM
          </span>
          {isConnected ? (
            <span className="island-meta text-[12px] font-mono-tabular">
              {latencyMs !== null ? `${latencyMs}ms` : "WS"}
            </span>
          ) : (
            <button
              type="button"
              onClick={reconnect}
              className="inline-flex items-center gap-1 px-2.5 py-0.5 rounded-full text-[11.5px] font-medium border-0 cursor-pointer transition-colors"
              style={{
                background: "var(--status-warn-bg)",
                color: "var(--status-warn)",
              }}
            >
              {isReconnecting ? (
                <>
                  <RefreshCw size={11} className="animate-spin" />
                  重连中{reconnectAttempts > 0 ? ` (${reconnectAttempts})` : ""}
                </>
              ) : (
                <>
                  <WifiOff size={11} />
                  点击重连
                </>
              )}
            </button>
          )}
        </div>

        {/* 待处理好友申请快捷入口 */}
        {pendingRequests > 0 && (
          <button
            type="button"
            onClick={() => setNavTab("contacts")}
            className="island-chip"
            title="前往通讯录处理好友申请"
          >
            <Bell size={12} />
            <span>{pendingRequests} 条好友申请</span>
          </button>
        )}

        <span className="island-divider" aria-hidden="true" />

        {/* 快捷轮换舞台背景 */}
        <button
          type="button"
          onClick={() =>
            updatePreferences({ wallpaper: nextWallpaperMode(preferences.wallpaper) })
          }
          className="island-action-btn"
          title={`当前背景：${preset.label}（点击切换下一个背景）`}
          aria-label={`切换背景，当前：${preset.label}`}
        >
          <Image size={13} />
          <span className="hidden md:inline">{preset.label}</span>
        </button>

        {/* 快捷开关 Liquid Glass 液态玻璃 */}
        <button
          type="button"
          onClick={() => updatePreferences({ liquidGlass: !isLiquidGlass })}
          className={`island-icon-btn ${isLiquidGlass ? "island-icon-btn--active" : ""}`}
          aria-pressed={isLiquidGlass}
          title={
            isLiquidGlass
              ? "关闭液态玻璃（Liquid Glass）"
              : "开启液态玻璃（Liquid Glass）"
          }
          aria-label="切换液态玻璃效果"
        >
          <Sparkles size={14} />
        </button>

        {/* 快捷切明暗主题 */}
        <button
          type="button"
          onClick={() =>
            updatePreferences({ theme: effectiveTheme === "dark" ? "light" : "dark" })
          }
          className="island-icon-btn"
          title={effectiveTheme === "dark" ? "切换到浅色模式" : "切换到曜石暗色模式"}
          aria-label="切换主题"
        >
          {effectiveTheme === "dark" ? <Sun size={14} /> : <Moon size={14} />}
        </button>
      </div>
    </div>
  );
}
