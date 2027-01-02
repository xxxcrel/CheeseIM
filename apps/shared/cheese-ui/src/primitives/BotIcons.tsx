import React from "react";

/**
 * 内置 Bot 品牌图标预设。
 * 供 CheeseWeb / CheeseDesk / CheeseCode 共享，零 SDK / Store / Tailwind 依赖。
 */
export type BotIconPreset =
  | "github"
  | "gitlab"
  | "gitea"
  | "jenkins"
  | "argocd"
  | "docker"
  | "prometheus"
  | "ci"
  | "generic";

export interface BotIconMeta {
  preset: BotIconPreset;
  label: string;
  bg: string;
  fg: string;
  border: string;
}

const BOT_ICON_META: Record<BotIconPreset, BotIconMeta> = {
  github: {
    preset: "github",
    label: "GitHub",
    bg: "rgba(148, 163, 184, 0.16)",
    fg: "var(--ink-primary, #1f2328)",
    border: "rgba(148, 163, 184, 0.34)",
  },
  gitlab: {
    preset: "gitlab",
    label: "GitLab",
    bg: "rgba(252, 109, 38, 0.14)",
    fg: "#e85d1a",
    border: "rgba(252, 109, 38, 0.34)",
  },
  gitea: {
    preset: "gitea",
    label: "Gitea",
    bg: "rgba(96, 153, 38, 0.15)",
    fg: "#589122",
    border: "rgba(96, 153, 38, 0.34)",
  },
  jenkins: {
    preset: "jenkins",
    label: "Jenkins",
    bg: "rgba(211, 56, 51, 0.14)",
    fg: "#d33833",
    border: "rgba(211, 56, 51, 0.34)",
  },
  argocd: {
    preset: "argocd",
    label: "Argo CD",
    bg: "rgba(239, 123, 77, 0.15)",
    fg: "#e36434",
    border: "rgba(239, 123, 77, 0.34)",
  },
  docker: {
    preset: "docker",
    label: "Docker",
    bg: "rgba(13, 183, 237, 0.14)",
    fg: "#0a9fd1",
    border: "rgba(13, 183, 237, 0.34)",
  },
  prometheus: {
    preset: "prometheus",
    label: "Prometheus",
    bg: "rgba(230, 82, 44, 0.14)",
    fg: "#d94823",
    border: "rgba(230, 82, 44, 0.34)",
  },
  ci: {
    preset: "ci",
    label: "CheeseIM CI",
    bg: "rgba(245, 184, 0, 0.16)",
    fg: "#d98200",
    border: "rgba(245, 184, 0, 0.38)",
  },
  generic: {
    preset: "generic",
    label: "Bot",
    bg: "rgba(139, 92, 246, 0.15)",
    fg: "#7c3aed",
    border: "rgba(139, 92, 246, 0.34)",
  },
};

export const BUILTIN_BOT_ICON_PRESETS: readonly BotIconPreset[] = [
  "github",
  "gitlab",
  "gitea",
  "jenkins",
  "argocd",
  "docker",
  "prometheus",
  "ci",
  "generic",
] as const;

export function getBotIconMeta(preset: BotIconPreset): BotIconMeta {
  return BOT_ICON_META[preset] ?? BOT_ICON_META.generic;
}

/**
 * 判定给定账号是否为 Bot 账号（命中可信白名单或符合 `*_bot` / `*-bot` 命名约定）。
 */
export function isBotUserId(
  userId?: string | null,
  trustedBotUserIds?: readonly string[],
): boolean {
  const id = (userId || "").trim();
  if (!id) return false;
  if (trustedBotUserIds && trustedBotUserIds.includes(id)) {
    return true;
  }
  return /(^|[_-])bot($|[_-])/i.test(id);
}

function matchPresetFromText(raw?: string | null): BotIconPreset | null {
  const s = (raw || "").trim().toLowerCase();
  if (!s) return null;
  if (s.includes("github") || /(^|[_-])gh([_-]|$)/.test(s) || s.includes("octocat")) {
    return "github";
  }
  if (s.includes("gitlab") || /(^|[_-])gl([_-]|$)/.test(s)) {
    return "gitlab";
  }
  if (s.includes("gitea") || s.includes("forgejo")) {
    return "gitea";
  }
  if (s.includes("jenkins")) {
    return "jenkins";
  }
  if (s.includes("argo")) {
    return "argocd";
  }
  if (s.includes("docker") || s.includes("k8s") || s.includes("kubernetes") || s.includes("helm")) {
    return "docker";
  }
  if (
    s.includes("prometheus") ||
    s.includes("grafana") ||
    s.includes("alert") ||
    s.includes("sentry") ||
    s.includes("pagerduty") ||
    s.includes("monitor")
  ) {
    return "prometheus";
  }
  if (
    /(^|[\s_-])ci([\s_-]|$)/.test(s) ||
    s.includes("cheese") ||
    s.includes("pipeline") ||
    s.includes("release") ||
    s.includes("build") ||
    s.includes("deploy")
  ) {
    return "ci";
  }
  return null;
}

/**
 * 按来源标识、Bot 账号与展示名确定性解析内置品牌图标。
 */
export function resolveBotIconPreset(input: {
  userId?: string | null;
  displayName?: string | null;
  source?: string | null;
  hint?: string | null;
}): BotIconPreset {
  return (
    matchPresetFromText(input.source) ||
    matchPresetFromText(input.hint) ||
    matchPresetFromText(input.userId) ||
    matchPresetFromText(input.displayName) ||
    "generic"
  );
}

export interface BotBrandIconProps {
  preset: BotIconPreset;
  size?: number;
  className?: string;
}

/**
 * 渲染纯 SVG 品牌图标（继承 currentColor）。
 */
export const BotBrandIcon: React.FC<BotBrandIconProps> = ({
  preset,
  size = 15,
  className,
}) => {
  switch (preset) {
    case "github":
      return (
        <svg
          width={size}
          height={size}
          viewBox="0 0 24 24"
          fill="currentColor"
          className={className}
          aria-hidden="true"
        >
          <path d="M12 2C6.477 2 2 6.59 2 12.253c0 4.53 2.865 8.372 6.839 9.728.5.095.682-.222.682-.494 0-.244-.009-.89-.014-1.747-2.782.62-3.369-1.375-3.369-1.375-.454-1.184-1.11-1.499-1.11-1.499-.908-.637.069-.624.069-.624 1.003.072 1.531 1.057 1.531 1.057.892 1.568 2.341 1.115 2.91.852.091-.663.35-1.116.636-1.372-2.221-.259-4.555-1.139-4.555-5.07 0-1.12.39-2.035 1.029-2.752-.103-.259-.446-1.303.098-2.716 0 0 .84-.276 2.75 1.051A9.36 9.36 0 0 1 12 6.836c.85.004 1.705.118 2.504.346 1.909-1.327 2.748-1.051 2.748-1.051.546 1.413.202 2.457.1 2.716.64.717 1.028 1.632 1.028 2.752 0 3.941-2.338 4.808-4.566 5.062.359.318.678.944.678 1.902 0 1.373-.012 2.48-.012 2.817 0 .275.18.594.688.493C19.138 20.62 22 16.78 22 12.253 22 6.59 17.523 2 12 2Z" />
        </svg>
      );
    case "gitlab":
      return (
        <svg
          width={size}
          height={size}
          viewBox="0 0 24 24"
          fill="currentColor"
          className={className}
          aria-hidden="true"
        >
          <path d="M22.65 14.39 12 22.13 1.35 14.39a.84.84 0 0 1-.3-.94l1.22-3.78 2.44-7.51a.42.42 0 0 1 .82 0l2.44 7.51h8.06l2.44-7.51a.42.42 0 0 1 .82 0l2.44 7.51 1.22 3.78a.84.84 0 0 1-.3.94Z" />
        </svg>
      );
    case "gitea":
      return (
        <svg
          width={size}
          height={size}
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.9"
          strokeLinecap="round"
          strokeLinejoin="round"
          className={className}
          aria-hidden="true"
        >
          <path d="M4.5 7.5h11.5v6.2a4.8 4.8 0 0 1-4.8 4.8H9.3a4.8 4.8 0 0 1-4.8-4.8V7.5Z" />
          <path d="M16 9h2.2a2.3 2.3 0 0 1 0 4.6H16" />
          <circle cx="10.25" cy="11.4" r="1.15" fill="currentColor" stroke="none" />
          <circle cx="10.25" cy="15.3" r="1.15" fill="currentColor" stroke="none" />
          <circle cx="13" cy="13.2" r="1.05" fill="currentColor" stroke="none" />
          <path d="M10.25 11.4v3.9M10.25 12.6l2.5.6" strokeWidth="1.35" />
        </svg>
      );
    case "jenkins":
      return (
        <svg
          width={size}
          height={size}
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.75"
          strokeLinecap="round"
          strokeLinejoin="round"
          className={className}
          aria-hidden="true"
        >
          <circle cx="12" cy="8.2" r="4.2" />
          <path d="M9.8 7.8h.01M14.2 7.8h.01" strokeWidth="2.1" />
          <path d="M10.4 10c.5.45 2.7.45 3.2 0" />
          <path d="M6.2 20.2c.6-3.1 2.7-5 5.8-5s5.2 1.9 5.8 5" />
          <path
            d="M12 15.2 9.4 13.8v2.8L12 15.2Zm0 0 2.6-1.4v2.8L12 15.2Z"
            fill="currentColor"
            stroke="none"
          />
        </svg>
      );
    case "argocd":
      return (
        <svg
          width={size}
          height={size}
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.8"
          strokeLinecap="round"
          strokeLinejoin="round"
          className={className}
          aria-hidden="true"
        >
          <circle cx="12" cy="12" r="8.5" />
          <polygon
            points="15.8,8.2 13.4,13.4 8.2,15.8 10.6,10.6"
            fill="currentColor"
            stroke="none"
          />
        </svg>
      );
    case "docker":
      return (
        <svg
          width={size}
          height={size}
          viewBox="0 0 24 24"
          fill="currentColor"
          className={className}
          aria-hidden="true"
        >
          <rect x="4.5" y="9" width="2.8" height="2.4" rx="0.4" />
          <rect x="8.1" y="9" width="2.8" height="2.4" rx="0.4" />
          <rect x="11.7" y="9" width="2.8" height="2.4" rx="0.4" />
          <rect x="8.1" y="5.8" width="2.8" height="2.4" rx="0.4" />
          <rect x="11.7" y="5.8" width="2.8" height="2.4" rx="0.4" />
          <path d="M2.5 12.6h14.4c1.2-.2 2.4-.9 3.1-1.9.9.7 1.3 1.7 1.1 2.8-.6 3.5-3.6 5.9-8.8 5.9-5.8 0-9.6-2.5-9.8-6.8Z" />
        </svg>
      );
    case "prometheus":
      return (
        <svg
          width={size}
          height={size}
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.8"
          strokeLinecap="round"
          strokeLinejoin="round"
          className={className}
          aria-hidden="true"
        >
          <path
            d="M12 3.2c1.8 2.4 3.5 4.4 3.5 7a3.5 3.5 0 0 1-7 0c0-1.6.7-3 1.6-4.2.2 1.1.8 1.8 1.5 2.2-.3-1.8-.2-3.5.4-5Z"
            fill="currentColor"
            stroke="none"
          />
          <path d="M7 16.5h10M8.5 19.5h7" />
        </svg>
      );
    case "ci":
      return (
        <svg
          width={size}
          height={size}
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.9"
          strokeLinecap="round"
          strokeLinejoin="round"
          className={className}
          aria-hidden="true"
        >
          <path d="M13 2.8 4.8 13.2h6.1L10.3 21.2l8.9-10.4h-6.1L13 2.8Z" fill="currentColor" stroke="none" />
        </svg>
      );
    case "generic":
    default:
      return (
        <svg
          width={size}
          height={size}
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.85"
          strokeLinecap="round"
          strokeLinejoin="round"
          className={className}
          aria-hidden="true"
        >
          <path d="M12 4V7" />
          <circle cx="12" cy="3.2" r="1.1" fill="currentColor" stroke="none" />
          <rect x="4.5" y="7.2" width="15" height="11.8" rx="3.2" />
          <circle cx="9.4" cy="12.6" r="1.2" fill="currentColor" stroke="none" />
          <circle cx="14.6" cy="12.6" r="1.2" fill="currentColor" stroke="none" />
          <path d="M9.6 16h4.8" />
        </svg>
      );
  }
};

export interface BotBrandAvatarProps {
  preset: BotIconPreset;
  size?: number;
  radius?: number;
  className?: string;
  title?: string;
}

/**
 * 统一的圆角方形 Bot 品牌头像容器（适用于群成员/机器人列表与聊天气泡头像）。
 */
export const BotBrandAvatar: React.FC<BotBrandAvatarProps> = ({
  preset,
  size = 26,
  radius = 8,
  className,
  title,
}) => {
  const meta = getBotIconMeta(preset);
  const iconSize = Math.max(12, Math.round(size * 0.56));
  return (
    <span
      className={className}
      title={title ?? meta.label}
      aria-hidden="true"
      style={{
        width: size,
        height: size,
        borderRadius: radius,
        backgroundColor: meta.bg,
        color: meta.fg,
        border: `1px solid ${meta.border}`,
        display: "inline-flex",
        alignItems: "center",
        justifyContent: "center",
        flexShrink: 0,
        boxSizing: "border-box",
      }}
    >
      <BotBrandIcon preset={preset} size={iconSize} />
    </span>
  );
};
