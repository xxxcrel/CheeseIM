import { useIMStore } from "../../context/IMStoreContext";

/**
 * 底部居中轻提示条，用于呈现操作反馈与错误提醒。
 */
export function ToastBar() {
  const toast = useIMStore((s) => s.toast);
  if (!toast) return null;

  return (
    <div
      role="status"
      aria-live="polite"
      className="fixed bottom-6 left-1/2 -translate-x-1/2 z-50 px-4 py-2 rounded-[10px] text-xs font-medium animate-toast-in"
      style={{
        background:
          toast.kind === "error"
            ? "var(--status-danger)"
            : toast.kind === "warn"
              ? "var(--status-warn)"
              : "var(--ink-primary)",
        color:
          toast.kind === "info"
            ? "var(--bg-canvas)"
            : "#ffffff",
        boxShadow: "var(--shadow-popover)",
      }}
    >
      {toast.text}
    </div>
  );
}
