import type { CSSProperties, ReactNode } from "react";

export interface InspectorSectionProps {
  title?: ReactNode;
  extra?: ReactNode;
  divider?: boolean;
  children: ReactNode;
  className?: string;
  style?: CSSProperties;
}

/**
 * 检查器/侧栏分区容器（仅依赖 tokens.css CSS 变量，不依赖 Tailwind 或 IMStore）。
 */
export function InspectorSection({
  title,
  extra,
  divider = false,
  children,
  className = "",
  style,
}: InspectorSectionProps) {
  return (
    <section
      className={className}
      style={{
        display: "flex",
        flexDirection: "column",
        gap: 8,
        ...(divider
          ? {
              paddingTop: 14,
              borderTop: "1px solid var(--border-hairline)",
            }
          : null),
        ...style,
      }}
    >
      {(title || extra) && (
        <div
          style={{
            display: "flex",
            alignItems: "center",
            justifyContent: "space-between",
            gap: 8,
            fontSize: 12,
            fontWeight: 600,
            color: "var(--ink-secondary)",
          }}
        >
          <span>{title}</span>
          {extra}
        </div>
      )}
      {children}
    </section>
  );
}

export interface SyncWatermarkItem {
  label: string;
  value: number | string;
}

export interface SyncWatermarkCardProps {
  items: readonly SyncWatermarkItem[];
  columns?: 2 | 3 | 4;
  className?: string;
  style?: CSSProperties;
}

/**
 * 同步水位指标网格卡片（仅依赖 tokens.css CSS 变量，零 SDK/Store 依赖）。
 */
export function SyncWatermarkCard({
  items,
  columns = 2,
  className = "",
  style,
}: SyncWatermarkCardProps) {
  return (
    <div
      className={className}
      style={{
        display: "grid",
        gridTemplateColumns: `repeat(${columns}, minmax(0, 1fr))`,
        gap: 6,
        ...style,
      }}
    >
      {items.map((stat) => (
        <div
          key={stat.label}
          style={{
            padding: "8px 10px",
            borderRadius: 8,
            background: "var(--bg-canvas)",
            border: "1px solid var(--border-hairline)",
          }}
        >
          <div style={{ fontSize: 11, color: "var(--ink-tertiary)", lineHeight: 1.3 }}>
            {stat.label}
          </div>
          <div
            style={{
              fontSize: 13,
              fontWeight: 600,
              marginTop: 2,
              color: "var(--ink-primary)",
              fontFamily:
                '"JetBrains Mono", ui-monospace, "SF Mono", Menlo, Monaco, Consolas, monospace',
              fontVariantNumeric: "tabular-nums",
            }}
          >
            {stat.value}
          </div>
        </div>
      ))}
    </div>
  );
}

export interface SurfaceCardProps {
  children: ReactNode;
  padding?: string | number;
  radius?: number;
  className?: string;
  style?: CSSProperties;
}

/**
 * 1px 描边圆角表面卡片（仅依赖 tokens.css CSS 变量，零 SDK/Store 依赖）。
 */
export function SurfaceCard({
  children,
  padding = 14,
  radius = 12,
  className = "",
  style,
}: SurfaceCardProps) {
  return (
    <div
      className={className}
      style={{
        padding,
        borderRadius: radius,
        background: "var(--bg-canvas)",
        border: "1px solid var(--border-hairline)",
        ...style,
      }}
    >
      {children}
    </div>
  );
}
