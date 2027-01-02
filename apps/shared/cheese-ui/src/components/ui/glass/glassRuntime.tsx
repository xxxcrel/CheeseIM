import type {
  ButtonHTMLAttributes,
  HTMLAttributes,
  MouseEvent as ReactMouseEvent,
  ReactNode,
} from "react";
import { X } from "lucide-react";
import { Checkbox } from "../../liquid-glass/controls/Checkbox";
import { Switch } from "../../liquid-glass/controls/Switch";
import { GlassButton, type GlassButtonSize } from "../../liquid-glass/glass-button";
import {
  GlassButtonGroup,
  GlassButtonGroupItem,
  type GlassButtonGroupSize,
} from "../../liquid-glass/glass-button-group";
import { GlassCard } from "../../liquid-glass/glass-card";
import { GlassDialog, GlassDialogContent } from "../../liquid-glass/glass-dialog";
import { GlassInput, type GlassInputSize } from "../../liquid-glass/glass-input";
import { GlassLayer, type GlassMaterial, type GlassOptics } from "../../liquid-glass/glass-layer";
import { GlassTabs, type GlassTabOption } from "../../liquid-glass/glass-tabs";

export interface LiquidSegmentedControlProps<T extends string> {
  ariaLabel: string;
  options: readonly GlassTabOption<T>[];
  value: T | null;
  onValueChange: (value: T) => void;
  orientation?: "horizontal" | "vertical";
  fullWidth?: boolean;
  size?: "sm" | "md" | "lg";
  highlightClassName?: string;
  className?: string;
}

/**
 * 液态玻璃分段控制器：基于官方 GlassTabs，随选项移动产生透镜折射与放大效果。
 */
export function LiquidSegmentedControl<T extends string>({
  ariaLabel,
  options,
  value,
  onValueChange,
  orientation = "horizontal",
  fullWidth = false,
  size = "sm",
  highlightClassName = "bg-[#f5b800]/16 border border-[#b45309]/35 dark:bg-[#f5b800]/14 dark:border-[#f5b800]/42",
  className = "",
}: LiquidSegmentedControlProps<T>) {
  const defaultTrack =
    /(^|\s)bg-/.test(className) ? "" : "bg-black/[0.06] dark:bg-white/[0.07]";
  return (
    <GlassTabs<T>
      aria-label={ariaLabel}
      options={options}
      value={value}
      onValueChange={onValueChange}
      orientation={orientation}
      size={size}
      highlightClassName={highlightClassName}
      className={`${defaultTrack} [&_button[aria-checked=true]]:!text-[#b45309] dark:[&_button[aria-checked=true]]:!text-[#fde047] ${
        fullWidth && orientation === "horizontal"
          ? "w-full [&_button]:flex-1 [&_button]:px-2"
          : ""
      } ${className}`}
    />
  );
}

export interface LiquidToggleSwitchProps {
  checked: boolean;
  onChange: (checked: boolean) => void;
  ariaLabel: string;
  disabled?: boolean;
  size?: "sm" | "md" | "lg";
  theme?: "light" | "dark";
}

/**
 * 液态玻璃开关：基于官方 controls/Switch，滑动与按压时旋钮膨胀为透明折射透镜。
 */
export function LiquidToggleSwitch({
  checked,
  onChange,
  ariaLabel,
  disabled = false,
  size = "sm",
  theme,
}: LiquidToggleSwitchProps) {
  return (
    <span aria-label={ariaLabel} className="inline-flex items-center">
      <Switch
        checked={checked}
        onChange={onChange}
        label=""
        size={size}
        theme={theme}
        color={theme === "dark" ? "#f5b800" : "#e5ac00"}
        disabled={disabled}
      />
    </span>
  );
}

export interface LiquidCheckboxProps {
  checked: boolean;
  onChange: (checked: boolean) => void;
  label?: string;
  ariaLabel?: string;
  size?: "sm" | "md" | "lg";
  theme?: "light" | "dark";
  disabled?: boolean;
}

/**
 * 液态玻璃复选框：基于官方 controls/Checkbox，勾选项置于透明折射玻璃盖下方。
 */
export function LiquidCheckbox({
  checked,
  onChange,
  label,
  ariaLabel,
  size = "sm",
  theme,
  disabled = false,
}: LiquidCheckboxProps) {
  return (
    <span aria-label={!label ? ariaLabel : undefined} className="inline-flex items-center">
      <Checkbox
        checked={checked}
        onChange={onChange}
        label={label ?? ""}
        size={size}
        shape="rounded"
        theme={theme}
        color={theme === "dark" ? "#f5b800" : "#e5ac00"}
        disabled={disabled}
      />
    </span>
  );
}

export type AdaptiveButtonVariant = "primary" | "secondary" | "danger" | "subtle";

export interface LiquidButtonProps
  extends Omit<ButtonHTMLAttributes<HTMLButtonElement>, "children"> {
  children?: ReactNode;
  variant?: AdaptiveButtonVariant;
  material?: GlassMaterial;
  size?: GlassButtonSize;
  iconOnly?: boolean;
}

const VARIANT_GLASS_CLASSES: Record<AdaptiveButtonVariant, string> = {
  primary:
    "bg-[#f5b800]/20 text-[#92400e] border border-[#b45309]/40 dark:bg-[#f5b800]/16 dark:text-[#fde047] dark:border-[#f5b800]/48",
  secondary:
    "bg-white text-[#111827] dark:bg-[#1c1d24] dark:text-[#f7f8f8]",
  subtle:
    "bg-[#eef1f6] text-[#374151] dark:bg-[#1e1f26] dark:text-[#e5e7eb]",
  danger:
    "bg-[#fef2f2] text-[#b91c1c] dark:bg-[#3a1d24] dark:text-[#f87171]",
};

const ICON_ONLY_SIZE: Record<GlassButtonSize, string> = {
  sm: "!w-8 !px-0",
  md: "!w-10 !px-0",
  lg: "!w-12 !px-0",
  xl: "!w-16 !px-0",
};

/**
 * 液态玻璃按钮：主操作与纯色底板使用 tinted 材质，壁纸/彩底上方可传入 material="clear"。
 */
export function LiquidButton({
  children,
  variant = "primary",
  material,
  size = "md",
  iconOnly = false,
  className = "",
  type = "button",
  onClick,
  ...rest
}: LiquidButtonProps) {
  const effectiveMaterial: GlassMaterial = material ?? "tinted";
  const colorClass =
    effectiveMaterial === "clear" ? "" : VARIANT_GLASS_CLASSES[variant];
  const iconOnlyClass = iconOnly ? ICON_ONLY_SIZE[size] : "";
  return (
    <GlassButton
      type={type}
      material={effectiveMaterial}
      size={size}
      onClick={
        onClick
          ? (event) => onClick(event as ReactMouseEvent<HTMLButtonElement>)
          : undefined
      }
      className={`${colorClass} ${iconOnlyClass} ${className}`}
      {...rest}
    >
      {children}
    </GlassButton>
  );
}

export interface AdaptiveActionItem {
  key: string;
  ariaLabel: string;
  title?: string;
  icon: ReactNode;
  active?: boolean;
  danger?: boolean;
  disabled?: boolean;
  onClick: () => void;
}

export interface LiquidButtonGroupProps {
  ariaLabel: string;
  items: readonly AdaptiveActionItem[];
  orientation?: "horizontal" | "vertical";
  size?: GlassButtonGroupSize;
  material?: GlassMaterial;
  tone?: "auto" | "dark";
  swellScale?: number;
  className?: string;
}

/**
 * 液态玻璃按钮组：一组关联操作共享同一块玻璃透镜，悬停或按压整体响应。
 */
export function LiquidButtonGroup({
  ariaLabel,
  items,
  orientation = "horizontal",
  size = "sm",
  material = "tinted",
  tone = "auto",
  swellScale,
  className = "",
}: LiquidButtonGroupProps) {
  const surfaceClass =
    tone === "dark"
      ? "bg-[#181920] text-[#e5e7eb] border border-white/12"
      : material === "tinted"
        ? "bg-[#eef1f6] text-[#1f2937] dark:bg-[#1a1b22] dark:text-[#f3f4f6]"
        : "text-[#1f2937] dark:text-[#f3f4f6]";
  const iconOnlyClass =
    orientation === "vertical"
      ? size === "lg"
        ? "!px-0 !w-10 !h-10 [&_svg]:!size-[18px]"
        : size === "sm"
          ? "!px-0 !w-8 !h-8"
          : "!px-0 !w-9 !h-9"
      : size === "lg"
        ? "!px-3 !min-w-10"
        : size === "md"
          ? "!px-2.5 !min-w-9"
          : "!px-2 !min-w-7";
  return (
    <GlassButtonGroup
      aria-label={ariaLabel}
      orientation={orientation}
      size={size}
      material={material}
      swellScale={swellScale}
      className={`${surfaceClass} ${className}`}
    >
      {items.map((item) => (
        <GlassButtonGroupItem
          key={item.key}
          aria-label={item.ariaLabel}
          title={item.title ?? item.ariaLabel}
          disabled={item.disabled}
          onClick={item.onClick}
          className={`${iconOnlyClass} ${
            item.danger
              ? "text-[#b91c1c] dark:text-[#f87171]"
              : item.active
                ? tone === "dark"
                  ? "text-white"
                  : "text-[#b45309] dark:text-[#fde047]"
                : ""
          }`}
        >
          {item.icon}
        </GlassButtonGroupItem>
      ))}
    </GlassButtonGroup>
  );
}

export interface LiquidCardProps extends HTMLAttributes<HTMLDivElement> {
  children?: ReactNode;
  material?: GlassMaterial;
  tint?: number;
  blur?: number;
  live?: boolean;
}

/**
 * 液态玻璃卡片：仅用于背景壁纸/动效舞台之上的前景卡片（如登录卡、空态卡片）。
 */
export function LiquidCard({
  children,
  material = "clear",
  tint,
  blur,
  live = false,
  className = "",
  ...rest
}: LiquidCardProps) {
  return (
    <GlassCard
      material={material}
      tint={tint}
      blur={blur}
      live={live}
      className={className}
      {...rest}
    >
      {children}
    </GlassCard>
  );
}

export interface LiquidInputProps {
  id?: string;
  type?: string;
  value: string;
  onValueChange: (value: string) => void;
  placeholder?: string;
  ariaLabel?: string;
  size?: GlassInputSize;
  start?: ReactNode;
  end?: ReactNode;
  clearable?: boolean;
  autoFocus?: boolean;
  disabled?: boolean;
  className?: string;
  inputClassName?: string;
}

/**
 * 液态玻璃单行输入框：基于官方 GlassInput，输入时右侧自动分离水滴清除按钮。
 */
export function LiquidInput({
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
  inputClassName = "",
}: LiquidInputProps) {
  return (
    <GlassInput
      id={id}
      type={type}
      value={value}
      onValueChange={onValueChange}
      placeholder={placeholder}
      aria-label={ariaLabel}
      size={size}
      start={start}
      end={end}
      clearable={clearable}
      clearLabel="清空"
      autoFocus={autoFocus}
      disabled={disabled}
      material="tinted"
      className={`w-full bg-[#eef1f6] text-[#111827] dark:bg-[#1b1c24] dark:text-[#f7f8f8] ${className}`}
      inputClassName={inputClassName}
    />
  );
}

export interface LiquidModalDialogProps {
  open: boolean;
  onClose: () => void;
  ariaLabel: string;
  title?: string;
  maxWidthClass?: string;
  align?: "center" | "top";
  children: ReactNode;
}

/**
 * 液态玻璃弹窗壳层：复用官方 GlassDialog（WebGL2 折射磨砂面板 + UI SDK 焦点陷阱与键盘关闭）。
 */
export function LiquidModalDialog({
  open,
  onClose,
  ariaLabel,
  title,
  maxWidthClass = "max-w-[420px]",
  align = "center",
  children,
}: LiquidModalDialogProps) {
  const alignClass = align === "top" ? "!mt-[15vh] !mb-auto" : "";
  return (
    <GlassDialog
      open={open}
      onOpenChange={(nextOpen) => {
        if (!nextOpen) onClose();
      }}
    >
      <GlassDialogContent
        aria-label={ariaLabel}
        dim={0.46}
        tint={0.86}
        blur={14}
        optics={{
          dark: {
            tint: 0.84,
            tintColor: "#141419",
            borderColor: "#ffffff",
            borderAlpha: 0.22,
          },
        }}
        className={`!w-[calc(100vw-2rem)] ${maxWidthClass} ${alignClass} !p-0 !gap-0 !rounded-[16px] text-[14px]`}
      >
        <div
          className="w-full rounded-[16px] overflow-hidden flex flex-col"
          style={{ color: "var(--ink-primary)" }}
        >
          {title && (
            <div
              className="h-12 px-5 shrink-0 flex items-center justify-between"
              style={{ borderBottom: "1px solid var(--border-hairline)" }}
            >
              <span className="text-[14px] font-semibold">{title}</span>
              <LiquidButton
                variant="subtle"
                size="sm"
                iconOnly
                aria-label="关闭弹窗"
                title="关闭"
                onClick={onClose}
              >
                <X size={15} />
              </LiquidButton>
            </div>
          )}
          {children}
        </div>
      </GlassDialogContent>
    </GlassDialog>
  );
}

export interface LiquidSurfaceLayerProps {
  material?: GlassMaterial;
  tint?: number;
  pull?: boolean;
  live?: boolean;
  optics?: GlassOptics;
}

/**
 * 轻量玻璃背景层：供悬浮胶囊（如 CheeseWeb 顶栏 DynamicIslandPill）叠加真实折射材质。
 */
export function LiquidSurfaceLayer({
  material = "clear",
  tint,
  pull = false,
  live = false,
  optics,
}: LiquidSurfaceLayerProps) {
  return (
    <GlassLayer
      material={material}
      tint={tint}
      pull={pull}
      live={live}
      optics={optics}
    />
  );
}
