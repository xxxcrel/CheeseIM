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
  | "agent"
  | "claude"
  | "codex"
  | "orca"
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
  agent: {
    preset: "agent",
    label: "AI Agent",
    bg: "rgba(245, 184, 0, 0.16)",
    fg: "#d97706",
    border: "rgba(245, 184, 0, 0.40)",
  },
  claude: {
    preset: "claude",
    label: "Claude Code",
    bg: "rgba(217, 119, 87, 0.16)",
    fg: "#d97757",
    border: "rgba(217, 119, 87, 0.38)",
  },
  codex: {
    preset: "codex",
    label: "Codex",
    bg: "rgba(16, 185, 129, 0.15)",
    fg: "#059669",
    border: "rgba(16, 185, 129, 0.36)",
  },
  orca: {
    preset: "orca",
    label: "Orchestrator",
    bg: "rgba(56, 189, 248, 0.15)",
    fg: "#0284c7",
    border: "rgba(56, 189, 248, 0.36)",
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
  "agent",
  "claude",
  "codex",
  "orca",
  "generic",
] as const;

export function getBotIconMeta(preset: BotIconPreset): BotIconMeta {
  return BOT_ICON_META[preset] ?? BOT_ICON_META.generic;
}

const SHA256_K = new Uint32Array([
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
  0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
  0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
  0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
  0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
  0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
]);

function sha256Prefix8Hex(input: string): string {
  const bytes = new TextEncoder().encode(input);
  const bitLen = bytes.length * 8;
  const paddedLen = Math.ceil((bytes.length + 9) / 64) * 64;
  const buf = new Uint8Array(paddedLen);
  buf.set(bytes);
  buf[bytes.length] = 0x80;
  const view = new DataView(buf.buffer);
  view.setUint32(paddedLen - 8, Math.floor(bitLen / 0x100000000), false);
  view.setUint32(paddedLen - 4, bitLen >>> 0, false);

  let h0 = 0x6a09e667;
  let h1 = 0xbb67ae85;
  let h2 = 0x3c6ef372;
  let h3 = 0xa54ff53a;
  let h4 = 0x510e527f;
  let h5 = 0x9b05688c;
  let h6 = 0x1f83d9ab;
  let h7 = 0x5be0cd19;
  const w = new Uint32Array(64);

  for (let offset = 0; offset < paddedLen; offset += 64) {
    for (let i = 0; i < 16; i += 1) {
      w[i] = view.getUint32(offset + i * 4, false);
    }
    for (let i = 16; i < 64; i += 1) {
      const s0 = ((w[i - 15] >>> 7) | (w[i - 15] << 25)) ^ ((w[i - 15] >>> 18) | (w[i - 15] << 14)) ^ (w[i - 15] >>> 3);
      const s1 = ((w[i - 2] >>> 17) | (w[i - 2] << 15)) ^ ((w[i - 2] >>> 19) | (w[i - 2] << 13)) ^ (w[i - 2] >>> 10);
      w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
    }
    let a = h0;
    let b = h1;
    let c = h2;
    let d = h3;
    let e = h4;
    let f = h5;
    let g = h6;
    let h = h7;
    for (let i = 0; i < 64; i += 1) {
      const S1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7));
      const ch = (e & f) ^ (~e & g);
      const t1 = (h + S1 + ch + SHA256_K[i] + w[i]) >>> 0;
      const S0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10));
      const maj = (a & b) ^ (a & c) ^ (b & c);
      const t2 = (S0 + maj) >>> 0;
      h = g;
      g = f;
      f = e;
      e = (d + t1) >>> 0;
      d = c;
      c = b;
      b = a;
      a = (t1 + t2) >>> 0;
    }
    h0 = (h0 + a) >>> 0;
    h1 = (h1 + b) >>> 0;
    h2 = (h2 + c) >>> 0;
    h3 = (h3 + d) >>> 0;
    h4 = (h4 + e) >>> 0;
    h5 = (h5 + f) >>> 0;
    h6 = (h6 + g) >>> 0;
    h7 = (h7 + h) >>> 0;
  }
  return h0.toString(16).padStart(8, "0");
}

/**
 * 判定给定 Bot 账号是否属于指定用户（与服务端 BotFacade.ownerBotPrefix 规则保持一致）。
 */
export function isOwnedBotUserId(
  botUserId?: string | null,
  ownerUserId?: string | null,
): boolean {
  const bid = (botUserId || "").trim().toLowerCase();
  const oid = (ownerUserId || "").trim();
  if (!bid || !oid) return false;
  return bid.startsWith(`bot_${sha256Prefix8Hex(oid)}_`);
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

const AGENT_ICON_PRESETS = new Set<BotIconPreset>([
  "agent",
  "claude",
  "codex",
  "orca",
]);

const INFRA_BOT_PRESETS = new Set<BotIconPreset>([
  "github",
  "gitlab",
  "gitea",
  "jenkins",
  "argocd",
  "docker",
  "prometheus",
  "ci",
]);

/**
 * 区分 AI Agent（个人托管 / Coding Agent / 编排器）与普通 CI / Webhook 通知机器人。
 */
export function isAgentBot(input: {
  userId?: string | null;
  displayName?: string | null;
  iconPreset?: string | null;
}): boolean {
  const preset = resolveBotIconPreset({
    userId: input.userId,
    displayName: input.displayName,
    hint: input.iconPreset,
  });
  if (AGENT_ICON_PRESETS.has(preset)) {
    return true;
  }
  if (INFRA_BOT_PRESETS.has(preset)) {
    return false;
  }
  // 用户自助托管的个人 Agent 账号前缀为 bot_<8hex>_<8hex>
  const uid = (input.userId || "").trim();
  return /^bot_[0-9a-f]{8}_[0-9a-f]{8}$/i.test(uid);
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
  if (s.includes("claude") || s.includes("anthropic")) {
    return "claude";
  }
  if (s.includes("codex") || s.includes("openai")) {
    return "codex";
  }
  if (s.includes("orca") || s.includes("orchestr") || s.includes("planner") || s.includes("swarm")) {
    return "orca";
  }
  if (
    s.includes("agent") ||
    s.includes("antigravity") ||
    /(^|[\s_-])agy([\s_-]|$)/.test(s) ||
    /(^|[\s_-])ai([\s_-]|$)/.test(s) ||
    s.includes("assistant") ||
    s.includes("copilot") ||
    s.includes("reviewer")
  ) {
    return "agent";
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
  const matched =
    matchPresetFromText(input.source) ||
    matchPresetFromText(input.hint) ||
    matchPresetFromText(input.userId) ||
    matchPresetFromText(input.displayName);
  if (matched) {
    return matched;
  }
  if (/^bot_[0-9a-f]{8}_[0-9a-f]{8}$/i.test((input.userId || "").trim())) {
    return "agent";
  }
  return "generic";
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
    case "claude":
      return (
        <svg
          width={size}
          height={size}
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="2.1"
          strokeLinecap="round"
          className={className}
          aria-hidden="true"
        >
          <path d="M12 3.2v17.6M3.2 12h17.6M5.8 5.8l12.4 12.4M18.2 5.8 5.8 18.2" />
        </svg>
      );
    case "codex":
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
          <polyline points="8 7 3.5 12 8 17" />
          <polyline points="16 7 20.5 12 16 17" />
          <line x1="13.5" y1="5.5" x2="10.5" y2="18.5" />
        </svg>
      );
    case "orca":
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
          <circle cx="12" cy="5.5" r="2.2" />
          <circle cx="5.5" cy="17.5" r="2.2" />
          <circle cx="18.5" cy="17.5" r="2.2" />
          <path d="M10.9 7.5 6.6 15.5M13.1 7.5l4.3 8M7.7 17.5h8.6" />
        </svg>
      );
    case "agent":
      return (
        <svg
          width={size}
          height={size}
          viewBox="0 0 24 24"
          fill="currentColor"
          className={className}
          aria-hidden="true"
        >
          <path d="M12 2.5 14.3 8.9 20.8 11.2 14.3 13.5 12 20 9.7 13.5 3.2 11.2 9.7 8.9 12 2.5Z" />
          <circle cx="18.8" cy="5.4" r="1.4" />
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
