import { WifiOff } from "lucide-react";
import { normalizeAppLocale } from "../../../../i18n/errors/index";
import { useIMStore } from "../../context/IMStoreContext";

/**
 * 断线/重连状态顶部提示条，仅在非 connected 状态时出现。
 */
export function OfflineBanner() {
  const connectionState = useIMStore((s) => s.connectionState);
  const reconnectAttempts = useIMStore((s) => s.reconnectAttempts);
  const reconnect = useIMStore((s) => s.reconnect);
  const locale = normalizeAppLocale(useIMStore((s) => s.preferences.locale));

  if (connectionState === "connected") return null;

  const isEn = locale === "en-US";
  const statusText =
    connectionState === "reconnecting"
      ? isEn
        ? `Disconnected. Reconnecting (attempt ${reconnectAttempts})...`
        : `连接已断开，正在执行第 ${reconnectAttempts} 次自动重连...`
      : connectionState === "connecting" || connectionState === "authenticating"
        ? isEn
          ? "Connecting to gateway and syncing conversations..."
          : "正在连接网关并同步增量会话..."
        : isEn
          ? "Gateway connection disconnected"
          : "网关连接已断开";

  return (
    <div
      className="h-9 px-4 shrink-0 flex items-center justify-between text-xs"
      style={{
        background: "var(--status-warn-bg)",
        color: "var(--status-warn)",
        borderBottom: "1px solid var(--border-hairline)",
      }}
    >
      <div className="flex items-center gap-2">
        <WifiOff size={13} />
        <span>{statusText}</span>
      </div>
      <button
        type="button"
        onClick={() => void reconnect()}
        className="text-xs font-medium underline bg-transparent border-0 cursor-pointer"
        style={{ color: "var(--status-warn)" }}
      >
        {isEn ? "Reconnect" : "立即重连"}
      </button>
    </div>
  );
}
