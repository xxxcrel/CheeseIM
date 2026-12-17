import {
  lazy,
  Suspense,
  type ButtonHTMLAttributes,
  type CSSProperties,
  type HTMLAttributes,
  type ReactNode,
} from "react";
import { useIMStore } from "../../../context/IMStoreContext";
import { resolveEffectiveTheme } from "../../../utils/format";
import type {
  AdaptiveActionItem,
  AdaptiveButtonVariant,
  LiquidSurfaceLayerProps,
} from "./glassRuntime";

const LazyLiquidSegmentedControl = lazy(() =>
  import("./glassRuntime").then((m) => ({ default: m.LiquidSegmentedControl })),
);
const LazyLiquidToggleSwitch = lazy(() =>
  import("./glassRuntime").then((m) => ({ default: m.LiquidToggleSwitch })),
);
const LazyLiquidCheckbox = lazy(() =>
  import("./glassRuntime").then((m) => ({ default: m.LiquidCheckbox })),
);
const LazyLiquidInput = lazy(() =>
  import("./glassRuntime").then((m) => ({ default: m.LiquidInput })),
);
const LazyLiquidButton = lazy(() =>
  import("./glassRuntime").then((m) => ({ default: m.LiquidButton })),
);
const LazyLiquidButtonGroup = lazy(() =>
  import("./glassRuntime").then((m) => ({ default: m.LiquidButtonGroup })),
);
const LazyLiquidCard = lazy(() =>
  import("./glassRuntime").then((m) => ({ default: m.LiquidCard })),
);
const LazyLiquidSurfaceLayer = lazy(() =>
  import("./glassRuntime").then((m) => ({ default: m.LiquidSurfaceLayer })),
);

export type { AdaptiveActionItem, AdaptiveButtonVariant };

/**
 * 读取当前是否开启 Liquid Glass 液态玻璃交互模式。
 */
export function useLiquidGlassEnabled(): boolean {
  return useIMStore((s) => Boolean(s.preferences.liquidGlass));
}

export interface AdaptiveSegmentedOption<T extends string> {
  value: T;
  label: ReactNode;
  icon?: ReactNode;
  ariaLabel?: string;
}

export interface AdaptiveSegmentedControlProps<T extends string> {
  ariaLabel: string;
  options: readonly AdaptiveSegmentedOption<T>[];
  value: T | null;
  onValueChange: (value: T) => void;
  orientation?: "horizontal" | "vertical";
  fullWidth?: boolean;
  roleMode?: "tablist" | "radiogroup";
  size?: "sm" | "md" | "lg";
  highlightClassName?: string;
  glassClassName?: string;
  className?: string;
}

/**
 * 双态自适应分段选择器：
 * 关闭 Liquid Glass 时渲染常规 .segmented-control（零 WebGL 开销）；开启时切换为 GlassTabs。
 */
export function AdaptiveSegmentedControl<T extends string>({
  ariaLabel,
  options,
  value,
  onValueChange,
  orientation = "horizontal",
  fullWidth = false,
  roleMode = "radiogroup",
  size = "sm",
  highlightClassName,
  glassClassName = "",
  className = "",
}: AdaptiveSegmentedControlProps<T>) {
  const liquidGlass = useLiquidGlassEnabled();

  const plain = (
    <div
      className={`segmented-control ${fullWidth ? "segmented-control--full" : ""} ${
        orientation === "vertical" ? "flex-col" : ""
      } ${className}`}
      role={roleMode}
      aria-label={ariaLabel}
    >
      {options.map((item) => {
        const active = value === item.value;
        return (
          <button
            key={item.value}
            type="button"
            role={roleMode === "tablist" ? "tab" : "radio"}
            aria-selected={roleMode === "tablist" ? active : undefined}
            aria-checked={roleMode === "radiogroup" ? active : undefined}
            aria-label={item.ariaLabel}
            onClick={() => onValueChange(item.value)}
            className={`segmented-item ${active ? "segmented-item--active" : ""}`}
          >
            {item.icon}
            {item.label}
          </button>
        );
      })}
    </div>
  );

  if (!liquidGlass) return plain;

  const glassOptions = options.map((o) => ({
    value: o.value,
    label: o.label,
    icon: o.icon,
    "aria-label": o.ariaLabel,
  }));

  return (
    <Suspense fallback={plain}>
      <LazyLiquidSegmentedControl
        ariaLabel={ariaLabel}
        options={glassOptions}
        value={value}
        onValueChange={(next) => onValueChange(next as T)}
        orientation={orientation}
        fullWidth={fullWidth}
        size={size}
        highlightClassName={highlightClassName}
        className={`${className} ${glassClassName}`}
      />
    </Suspense>
  );
}

export interface AdaptiveSwitchProps {
  checked: boolean;
  onChange: (checked: boolean) => void;
  ariaLabel: string;
  disabled?: boolean;
  size?: "sm" | "md" | "lg";
}

/**
 * 双态自适应开关：关闭时渲染纯 CSS .toggle-switch，开启时切换为 Liquid Glass Switch。
 */
export function AdaptiveSwitch({
  checked,
  onChange,
  ariaLabel,
  disabled = false,
  size = "sm",
}: AdaptiveSwitchProps) {
  const liquidGlass = useLiquidGlassEnabled();
  const themePref = useIMStore((s) => s.preferences.theme);
  const effectiveTheme = resolveEffectiveTheme(themePref);

  const plain = (
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      aria-label={ariaLabel}
      disabled={disabled}
      onClick={() => onChange(!checked)}
      className={`toggle-switch ${checked ? "toggle-switch--on" : ""}`}
    >
      <span className="toggle-switch__thumb" />
    </button>
  );

  if (!liquidGlass) return plain;

  return (
    <Suspense fallback={plain}>
      <LazyLiquidToggleSwitch
        checked={checked}
        onChange={onChange}
        ariaLabel={ariaLabel}
        disabled={disabled}
        size={size}
        theme={effectiveTheme}
      />
    </Suspense>
  );
}

export interface AdaptiveCheckboxProps {
  checked: boolean;
  onChange: (checked: boolean) => void;
  label?: string;
  ariaLabel?: string;
  disabled?: boolean;
  size?: "sm" | "md" | "lg";
}

/**
 * 双态自适应复选框：关闭时渲染原生 checkbox，开启时切换为 Liquid Glass Checkbox。
 */
export function AdaptiveCheckbox({
  checked,
  onChange,
  label,
  ariaLabel,
  disabled = false,
  size = "sm",
}: AdaptiveCheckboxProps) {
  const liquidGlass = useLiquidGlassEnabled();
  const themePref = useIMStore((s) => s.preferences.theme);
  const effectiveTheme = resolveEffectiveTheme(themePref);

  const plain = (
    <label className="inline-flex items-center gap-1.5 cursor-pointer select-none">
      <input
        type="checkbox"
        checked={checked}
        disabled={disabled}
        aria-label={ariaLabel ?? label}
        onChange={(e) => onChange(e.target.checked)}
        className="w-3.5 h-3.5 rounded accent-[var(--accent)] cursor-pointer"
      />
      {label ? <span>{label}</span> : null}
    </label>
  );

  if (!liquidGlass) return plain;

  return (
    <Suspense fallback={plain}>
      <LazyLiquidCheckbox
        checked={checked}
        onChange={onChange}
        label={label}
        ariaLabel={ariaLabel}
        size={size}
        theme={effectiveTheme}
        disabled={disabled}
      />
    </Suspense>
  );
}

export interface AdaptiveInputProps {
  id?: string;
  type?: string;
  value: string;
  onValueChange: (value: string) => void;
  placeholder?: string;
  ariaLabel?: string;
  size?: "sm" | "md" | "lg";
  start?: ReactNode;
  end?: ReactNode;
  clearable?: boolean;
  autoFocus?: boolean;
  disabled?: boolean;
  className?: string;
  glassClassName?: string;
  inputClassName?: string;
}

/**
 * 双态自适应单行输入框：关闭时使用 .editorial-input / .input-shell，开启时切换为 GlassInput。
 */
export function AdaptiveInput({
  id,
  type,
  value,
  onValueChange,
  placeholder,
  ariaLabel,
  size = "md",
  start,
  end,
  clearable = true,
  autoFocus,
  disabled,
  className = "",
  glassClassName = "",
  inputClassName = "",
}: AdaptiveInputProps) {
  const liquidGlass = useLiquidGlassEnabled();

  const plain = start || end ? (
    <div
      className={`input-shell h-9 px-2.5 rounded-[9px] flex items-center gap-2 ${className}`}
    >
      {start}
      <input
        id={id}
        type={type}
        aria-label={ariaLabel}
        value={value}
        onChange={(e) => onValueChange(e.target.value)}
        placeholder={placeholder}
        autoFocus={autoFocus}
        disabled={disabled}
        className={`plain-input w-full text-[13px] ${inputClassName}`}
      />
      {end}
    </div>
  ) : (
    <input
      id={id}
      type={type}
      aria-label={ariaLabel}
      value={value}
      onChange={(e) => onValueChange(e.target.value)}
      placeholder={placeholder}
      autoFocus={autoFocus}
      disabled={disabled}
      className={`editorial-input ${className} ${inputClassName}`}
    />
  );

  if (!liquidGlass) return plain;

  return (
    <Suspense fallback={plain}>
      <LazyLiquidInput
        id={id}
        type={type}
        value={value}
        onValueChange={onValueChange}
        placeholder={placeholder}
        ariaLabel={ariaLabel}
        size={size}
        start={start}
        end={end}
        clearable={clearable}
        autoFocus={autoFocus}
        disabled={disabled}
        className={`${className} ${glassClassName}`}
        inputClassName={inputClassName}
      />
    </Suspense>
  );
}

export interface AdaptiveButtonProps
  extends Omit<ButtonHTMLAttributes<HTMLButtonElement>, "children"> {
  children?: ReactNode;
  variant?: AdaptiveButtonVariant;
  glassMaterial?: "clear" | "tinted";
  glassSize?: "sm" | "md" | "lg" | "xl";
  glassIconOnly?: boolean;
  /** 仅在关闭 Liquid Glass 时追加的类名（避免 text-xs / h-9 / py-1.5 破坏 GlassButton 比例） */
  plainClassName?: string;
  glassClassName?: string;
}

const PLAIN_VARIANT_CLASS: Record<AdaptiveButtonVariant, string> = {
  primary: "editorial-btn editorial-btn-primary",
  secondary: "editorial-btn editorial-btn-secondary",
  subtle: "editorial-btn editorial-btn-subtle",
  danger: "editorial-btn editorial-btn-danger",
};

const PLAIN_SIZE_CLASS: Record<"sm" | "md" | "lg" | "xl", string> = {
  sm: "editorial-btn--sm",
  md: "editorial-btn--md",
  lg: "editorial-btn--lg",
  xl: "editorial-btn--lg",
};

/**
 * 双态自适应按钮：关闭时使用统一 .editorial-btn + 语义变体与尺寸阶梯，开启时使用 GlassButton。
 */
export function AdaptiveButton({
  children,
  variant = "primary",
  glassMaterial,
  glassSize = "md",
  glassIconOnly = false,
  plainClassName = "",
  glassClassName = "",
  className = "",
  type = "button",
  ...rest
}: AdaptiveButtonProps) {
  const liquidGlass = useLiquidGlassEnabled();

  const plainBaseClass =
    variant === "subtle" && glassIconOnly
      ? "editorial-icon-btn"
      : `${PLAIN_VARIANT_CLASS[variant]} ${PLAIN_SIZE_CLASS[glassSize]}`;

  const plain = (
    <button
      type={type}
      className={`${plainBaseClass} ${className} ${plainClassName}`}
      {...rest}
    >
      {children}
    </button>
  );

  if (!liquidGlass) return plain;

  return (
    <Suspense fallback={plain}>
      <LazyLiquidButton
        type={type}
        variant={variant}
        material={glassMaterial}
        size={glassSize}
        iconOnly={glassIconOnly}
        className={`${className} ${glassClassName}`}
        {...rest}
      >
        {children}
      </LazyLiquidButton>
    </Suspense>
  );
}

export interface AdaptiveButtonGroupProps {
  ariaLabel: string;
  items: readonly AdaptiveActionItem[];
  orientation?: "horizontal" | "vertical";
  glassMaterial?: "clear" | "tinted";
  glassSize?: "sm" | "md" | "lg";
  glassTone?: "auto" | "dark";
  glassSwellScale?: number;
  className?: string;
}

/**
 * 双态自适应操作按钮组：用于消息悬停操作胶囊、顶栏工具组与侧边纵向工具栏。
 */
export function AdaptiveButtonGroup({
  ariaLabel,
  items,
  orientation = "horizontal",
  glassMaterial = "tinted",
  glassSize = "sm",
  glassTone = "auto",
  glassSwellScale,
  className = "",
}: AdaptiveButtonGroupProps) {
  const liquidGlass = useLiquidGlassEnabled();

  const plain = (
    <div
      className={`flex ${
        orientation === "vertical" ? "flex-col items-center gap-2" : "items-center gap-1.5"
      } shrink-0 ${className}`}
      aria-label={ariaLabel}
    >
      {items.map((item) => (
        <button
          key={item.key}
          type="button"
          className={
            glassTone === "dark"
              ? `rail-nav-btn ${item.active ? "rail-nav-btn--active" : ""}`
              : "editorial-icon-btn"
          }
          aria-label={item.ariaLabel}
          aria-pressed={item.active !== undefined ? item.active : undefined}
          title={item.title ?? item.ariaLabel}
          disabled={item.disabled}
          onClick={item.onClick}
          style={
            glassTone !== "dark" && item.active
              ? { background: "var(--accent-soft)", color: "var(--accent)" }
              : undefined
          }
        >
          {item.icon}
        </button>
      ))}
    </div>
  );

  if (!liquidGlass) return plain;

  return (
    <Suspense fallback={plain}>
      <LazyLiquidButtonGroup
        ariaLabel={ariaLabel}
        items={items}
        orientation={orientation}
        size={glassSize}
        material={glassMaterial}
        tone={glassTone}
        swellScale={glassSwellScale}
        className={`wails-nodrag ${className}`}
      />
    </Suspense>
  );
}

export interface AdaptiveCardProps extends HTMLAttributes<HTMLDivElement> {
  children?: ReactNode;
  glassEnabled?: boolean;
  glassTint?: number;
  glassBlur?: number;
  glassLive?: boolean;
  glassClassName?: string;
  plainStyle?: CSSProperties;
}

/**
 * 双态自适应前景卡片：仅在存在背景壁纸/舞台时开启玻璃折射，避免无意义玻璃堆叠。
 */
export function AdaptiveCard({
  children,
  glassEnabled = true,
  glassTint,
  glassBlur,
  glassLive = false,
  glassClassName = "",
  plainStyle,
  className = "",
  style,
  ...rest
}: AdaptiveCardProps) {
  const liquidGlass = useLiquidGlassEnabled();

  const plain = (
    <div className={className} style={{ ...plainStyle, ...style }} {...rest}>
      {children}
    </div>
  );

  if (!liquidGlass || !glassEnabled) return plain;

  return (
    <Suspense fallback={plain}>
      <LazyLiquidCard
        material="clear"
        tint={glassTint}
        blur={glassBlur}
        live={glassLive}
        className={`${className} ${glassClassName}`}
        style={style}
        {...rest}
      >
        {children}
      </LazyLiquidCard>
    </Suspense>
  );
}

/**
 * 条件式玻璃覆盖层：供宿主自定义悬浮容器（如 DynamicIslandPill）在开启 Liquid Glass 时叠加折射层。
 */
export function AdaptiveGlassLayer(props: LiquidSurfaceLayerProps) {
  const liquidGlass = useLiquidGlassEnabled();
  if (!liquidGlass) return null;
  return (
    <Suspense fallback={null}>
      <LazyLiquidSurfaceLayer {...props} />
    </Suspense>
  );
}
