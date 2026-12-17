import { lazy, Suspense, type ReactNode } from "react";
import { X } from "lucide-react";
import { useLiquidGlassEnabled } from "./glass/AdaptiveControls";

const LazyLiquidModalDialog = lazy(() =>
  import("./glass/glassRuntime").then((m) => ({ default: m.LiquidModalDialog })),
);

export interface ModalShellProps {
  open: boolean;
  onClose: () => void;
  ariaLabel: string;
  /** 传入标题时自动渲染标准顶栏与关闭按钮；不传时由子内容自定义顶部（如搜索框） */
  title?: string;
  maxWidthClass?: string;
  align?: "center" | "top";
  children: ReactNode;
}

/**
 * 统一悬浮模态框壳层：提供一致的遮罩、入场动效、点击外部关闭与标准标题栏；
 * 开启 Liquid Glass 时自动切换为 WebGL2 折射弹窗 GlassDialog。
 */
export function ModalShell({
  open,
  onClose,
  ariaLabel,
  title,
  maxWidthClass = "max-w-[420px]",
  align = "center",
  children,
}: ModalShellProps) {
  const liquidGlass = useLiquidGlassEnabled();

  if (!open) return null;

  const plain = (
    <div
      role="dialog"
      aria-modal="true"
      aria-label={ariaLabel}
      className={`fixed inset-0 z-50 flex justify-center p-4 backdrop-blur-[2px] ${
        align === "top" ? "items-start pt-[12vh]" : "items-center"
      }`}
      style={{ background: "rgba(4, 4, 8, 0.64)" }}
      onClick={onClose}
    >
      <div
        className={`animate-modal-in w-full ${maxWidthClass} rounded-[14px] overflow-hidden`}
        style={{
          background: "var(--bg-elevated)",
          border: "1px solid var(--border-strong)",
          boxShadow: "var(--shadow-modal)",
        }}
        onClick={(e) => e.stopPropagation()}
      >
        {title && (
          <div
            className="h-12 px-5 flex items-center justify-between"
            style={{ borderBottom: "1px solid var(--border-hairline)" }}
          >
            <span className="text-[14px] font-semibold">{title}</span>
            <button
              type="button"
              aria-label="关闭弹窗"
              className="editorial-icon-btn"
              onClick={onClose}
            >
              <X size={16} />
            </button>
          </div>
        )}
        {children}
      </div>
    </div>
  );

  if (!liquidGlass) return plain;

  return (
    <Suspense fallback={plain}>
      <LazyLiquidModalDialog
        open={open}
        onClose={onClose}
        ariaLabel={ariaLabel}
        title={title}
        maxWidthClass={maxWidthClass}
        align={align}
      >
        {children}
      </LazyLiquidModalDialog>
    </Suspense>
  );
}
