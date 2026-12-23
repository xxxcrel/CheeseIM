import { AlertCircle, AlertTriangle, Check } from "lucide-react";
import { formatErrorDisplay, normalizeAppLocale } from "../../../../i18n/errors/index";
import { useIMStore } from "../../context/IMStoreContext";

/**
 * 底部居中轻提示胶囊：深色浮层材质 + 左侧状态圆角图标徽章，用于呈现操作反馈与错误提醒。
 */
export function ToastBar() {
  const toast = useIMStore((s) => s.toast);
  const locale = normalizeAppLocale(useIMStore((s) => s.preferences.locale));
  if (!toast) return null;

  const displayText = toast.error ? formatErrorDisplay(locale, toast.error) : toast.text;

  const isError = toast.kind === "error";
  const isWarn = toast.kind === "warn";

  const badgeBg = isError
    ? "var(--status-danger-bg)"
    : isWarn
      ? "var(--status-warn-bg)"
      : "var(--selection-bg)";
  const badgeBorder = isError
    ? "rgba(248, 113, 113, 0.36)"
    : isWarn
      ? "rgba(251, 191, 36, 0.36)"
      : "var(--selection-border)";
  const badgeColor = isError
    ? "var(--status-danger)"
    : isWarn
      ? "var(--status-warn)"
      : "var(--selection-ink)";

  return (
    <div
      role="status"
      aria-live="polite"
      className="fixed bottom-6 left-1/2 -translate-x-1/2 z-50 pl-2.5 pr-4 py-2 rounded-[12px] text-[12.5px] font-medium inline-flex items-center gap-2.5 animate-toast-in"
      style={{
        background: "var(--bg-elevated)",
        color: "var(--ink-primary)",
        border: "1px solid var(--border-strong)",
        boxShadow: "var(--shadow-floating)",
      }}
    >
      <span
        className="w-5 h-5 rounded-[6px] inline-flex items-center justify-center shrink-0"
        style={{
          background: badgeBg,
          border: `1px solid ${badgeBorder}`,
          color: badgeColor,
        }}
      >
        {isError ? (
          <AlertCircle size={12} strokeWidth={2.2} />
        ) : isWarn ? (
          <AlertTriangle size={12} strokeWidth={2.2} />
        ) : (
          <Check size={12} strokeWidth={2.5} />
        )}
      </span>
      <span>{displayText}</span>
    </div>
  );
}
