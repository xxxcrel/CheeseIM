import React from "react";

export interface UnreadBadgeProps {
  /** 未读数量；<= 0 时不渲染 */
  count?: number;
  /** 最大展示上限，超出后显示 `{max}+`（默认 99） */
  max?: number;
  /** `sm`: 导航角标/页签角标（16px）；`md`: 会话列表/通知行（18px） */
  size?: "sm" | "md";
  /** 勿扰/静默未读态：使用低对比中性胶囊，不抢占红色视觉焦点 */
  muted?: boolean;
  /** 悬浮在图标角落时的外圈隔离环颜色（例如 `var(--bg-rail)`） */
  ringColor?: string;
  ariaLabel?: string;
  className?: string;
  style?: React.CSSProperties;
}

/**
 * 全端统一未读角标原语（圆润胶囊形态 + 等宽数字 + 统一珊瑚红/静默中性色）。
 * 零 SDK / Store / Tailwind 依赖，供 CheeseWeb / CheeseDesk / CheeseCode 共同复用。
 */
export const UnreadBadge: React.FC<UnreadBadgeProps> = ({
  count = 0,
  max = 99,
  size = "md",
  muted = false,
  ringColor,
  ariaLabel,
  className,
  style,
}) => {
  if (!Number.isFinite(count) || count <= 0) {
    return null;
  }
  const text = count > max ? `${max}+` : String(Math.floor(count));
  const isSm = size === "sm";
  const height = isSm ? 16 : 18;
  const horizontalPad = text.length === 1 ? 0 : isSm ? 4.5 : 5.5;

  const ringShadow = ringColor ? `0 0 0 2px ${ringColor}` : undefined;
  const depthShadow = muted ? undefined : "0 1px 2px rgba(239, 68, 68, 0.28)";
  const boxShadow = [ringShadow, depthShadow].filter(Boolean).join(", ") || undefined;

  return (
    <span
      className={className}
      aria-label={ariaLabel ?? `未读 ${count} 条`}
      style={{
        display: "inline-flex",
        alignItems: "center",
        justifyContent: "center",
        boxSizing: "border-box",
        minWidth: height,
        height,
        padding: `0 ${horizontalPad}px`,
        borderRadius: 9999,
        fontSize: isSm ? 10 : 10.5,
        fontWeight: 600,
        lineHeight: 1,
        fontVariantNumeric: "tabular-nums",
        letterSpacing: "-0.01em",
        flexShrink: 0,
        userSelect: "none",
        pointerEvents: "none",
        backgroundColor: muted
          ? "var(--bg-surface, rgba(148, 163, 184, 0.18))"
          : "var(--unread-badge-bg, var(--cheese-unread-bg, #ef4444))",
        color: muted
          ? "var(--ink-secondary, #94a3b8)"
          : "var(--unread-badge-ink, var(--cheese-unread-ink, #ffffff))",
        border: muted
          ? "1px solid var(--border-subtle, rgba(148, 163, 184, 0.28))"
          : "none",
        boxShadow,
        ...style,
      }}
    >
      {text}
    </span>
  );
};
