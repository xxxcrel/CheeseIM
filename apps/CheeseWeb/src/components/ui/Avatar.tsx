import type { ReactNode } from "react";
import { UsersRound } from "lucide-react";
import { getAvatarTone, getInitials } from "../../utils/format";

export type AvatarSize = "xs" | "sm" | "md" | "lg" | "xl";

const SIZE_STYLES: Record<AvatarSize, { box: string; icon: number }> = {
  xs: { box: "w-7 h-7 rounded-[8px] text-[11px]", icon: 13 },
  sm: { box: "w-8 h-8 rounded-[9px] text-xs", icon: 15 },
  md: { box: "w-[34px] h-[34px] rounded-[10px] text-xs", icon: 15 },
  lg: { box: "w-9 h-9 rounded-[10px] text-[13px]", icon: 16 },
  xl: { box: "w-14 h-14 rounded-[16px] text-[19px] tracking-tight", icon: 22 },
};

export interface AvatarProps {
  /** 用于确定性着色的种子（通常为 userId / groupId / conversationId） */
  seed: string;
  /** 用于提取头像缩写字符的文本（通常为昵称或手机号） */
  label?: string;
  size?: AvatarSize;
  kind?: "user" | "group";
  /** 空态兜底图标（当 seed 与 label 均为空时展示） */
  emptyIcon?: ReactNode;
  /** 是否显示外圈描边环（用于登录卡片头像预览等强调位） */
  ring?: boolean;
  className?: string;
}

/**
 * 统一头像原语：封装低饱和度确定性色板、手机号尾号/首字母缩写及群聊图标，
 * 避免在各业务面板重复手写配色与尺寸样式。
 */
export function Avatar({
  seed,
  label,
  size = "lg",
  kind = "user",
  emptyIcon,
  ring = false,
  className = "",
}: AvatarProps) {
  const effectiveLabel = (label ?? seed).trim();
  const hasIdentity = Boolean(seed.trim() || effectiveLabel);
  const tone = getAvatarTone(seed.trim() || effectiveLabel || "CheeseWeb");
  const spec = SIZE_STYLES[size];

  return (
    <div
      className={`${spec.box} shrink-0 flex items-center justify-center font-semibold select-none transition-colors ${className}`}
      style={{
        background: hasIdentity ? tone.bg : "var(--bg-surface)",
        color: hasIdentity ? tone.fg : "var(--ink-tertiary)",
        boxShadow: ring
          ? "0 0 0 4px var(--bg-canvas), 0 0 0 5px var(--border-hairline)"
          : undefined,
      }}
    >
      {kind === "group" ? (
        <UsersRound size={spec.icon} />
      ) : hasIdentity ? (
        getInitials(effectiveLabel)
      ) : (
        emptyIcon ?? null
      )}
    </div>
  );
}
