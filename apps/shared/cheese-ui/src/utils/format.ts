import { ReceiveOption, type ThemeMode, type UIPreferences } from "../types/im";
export {
  buildDirectConversationId,
  buildGroupConversationId,
  decodeMessageContentPayload,
  decodeUtf8,
  deriveConversationIdFromMessage,
  deriveTargetFromConversationId,
  encodeUtf8,
  isNotificationConversation,
  isNotificationMessage,
  isRawNotificationJson,
} from "@cheeseim/sdk";

export function resolveEffectiveTheme(theme: ThemeMode): "light" | "dark" {
  if (theme === "dark") return "dark";
  if (theme === "light") return "light";
  if (typeof window !== "undefined" && window.matchMedia?.("(prefers-color-scheme: dark)").matches) {
    return "dark";
  }
  return "light";
}

export function applyVisualPreferences(
  prefs: Pick<UIPreferences, "theme" | "density" | "liquidGlass">,
): void {
  if (typeof document === "undefined") return;
  const root = document.documentElement;
  root.setAttribute("data-theme", resolveEffectiveTheme(prefs.theme));
  root.setAttribute("data-density", prefs.density);
  root.setAttribute("data-liquid-glass", prefs.liquidGlass ? "on" : "off");
}

export function formatListTimestamp(tsMs: number): string {
  if (!tsMs) return "";
  const date = new Date(tsMs);
  const now = new Date();
  const sameDay =
    date.getFullYear() === now.getFullYear() &&
    date.getMonth() === now.getMonth() &&
    date.getDate() === now.getDate();
  if (sameDay) {
    return `${pad2(date.getHours())}:${pad2(date.getMinutes())}`;
  }
  const yesterday = new Date(now);
  yesterday.setDate(now.getDate() - 1);
  const isYesterday =
    date.getFullYear() === yesterday.getFullYear() &&
    date.getMonth() === yesterday.getMonth() &&
    date.getDate() === yesterday.getDate();
  if (isYesterday) {
    return "昨天";
  }
  if (date.getFullYear() === now.getFullYear()) {
    return `${pad2(date.getMonth() + 1)}/${pad2(date.getDate())}`;
  }
  return `${date.getFullYear()}/${pad2(date.getMonth() + 1)}/${pad2(date.getDate())}`;
}

export function formatMessageTime(tsMs: number): string {
  if (!tsMs) return "";
  const d = new Date(tsMs);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

export function formatDateDivider(tsMs: number): string {
  if (!tsMs) return "";
  const date = new Date(tsMs);
  const now = new Date();
  if (
    date.getFullYear() === now.getFullYear() &&
    date.getMonth() === now.getMonth() &&
    date.getDate() === now.getDate()
  ) {
    return "今天";
  }
  const yesterday = new Date(now);
  yesterday.setDate(now.getDate() - 1);
  if (
    date.getFullYear() === yesterday.getFullYear() &&
    date.getMonth() === yesterday.getMonth() &&
    date.getDate() === yesterday.getDate()
  ) {
    return "昨天";
  }
  return `${date.getFullYear()}年${date.getMonth() + 1}月${date.getDate()}日`;
}

export function isSameCalendarDay(aMs: number, bMs: number): boolean {
  const a = new Date(aMs);
  const b = new Date(bMs);
  return (
    a.getFullYear() === b.getFullYear() &&
    a.getMonth() === b.getMonth() &&
    a.getDate() === b.getDate()
  );
}

export function getInitials(label: string): string {
  const clean = label.trim();
  if (!clean) return "?";
  const chars = Array.from(clean);
  if (/[\u4e00-\u9fa5]/.test(chars[0])) {
    return chars.slice(-2).join("");
  }
  if (/^\d+$/.test(clean) && clean.length >= 4) {
    return clean.slice(-2);
  }
  const words = clean.split(/[\s_-]+/).filter(Boolean);
  if (words.length >= 2) {
    return (words[0][0] + words[1][0]).toUpperCase();
  }
  return clean.slice(0, 2).toUpperCase();
}

export interface AvatarTone {
  bg: string;
  fg: string;
}

const AVATAR_TONES: AvatarTone[] = [
  { bg: "#e0ecff", fg: "#1e40af" },
  { bg: "#dcfce7", fg: "#166534" },
  { bg: "#fef3c7", fg: "#92400e" },
  { bg: "#e0f2fe", fg: "#075985" },
  { bg: "#ede9fe", fg: "#5b21b6" },
  { bg: "#ffe4e6", fg: "#9f1239" },
  { bg: "#e7e5e4", fg: "#44403c" },
  { bg: "#ccfbf1", fg: "#115e59" },
];

/**
 * 按用户或群组 ID 生成确定性低饱和度头像色盘，文字对比度 >= 4.5:1。
 */
export function getAvatarTone(seed: string): AvatarTone {
  const s = seed.trim() || "cheese";
  let hash = 0;
  for (let i = 0; i < s.length; i++) {
    hash = (hash * 31 + s.charCodeAt(i)) >>> 0;
  }
  return AVATAR_TONES[hash % AVATAR_TONES.length];
}

export function receiveOptionLabel(opt: number): string {
  switch (opt) {
    case ReceiveOption.BLOCK:
      return "屏蔽消息";
    case ReceiveOption.DO_NOT_DISTURB:
      return "消息免打扰";
    default:
      return "正常接收";
  }
}

export function generateId(prefix: string): string {
  const rand =
    typeof crypto !== "undefined" && typeof crypto.randomUUID === "function"
      ? crypto.randomUUID().replace(/-/g, "").slice(0, 12)
      : Math.random().toString(36).slice(2, 14);
  return `${prefix}-${Date.now().toString(36)}-${rand}`;
}

export function formatBytes(bytes: number): string {
  if (!bytes || bytes <= 0) return "0 B";
  const units = ["B", "KB", "MB", "GB"];
  let val = bytes;
  let idx = 0;
  while (val >= 1024 && idx < units.length - 1) {
    val /= 1024;
    idx += 1;
  }
  return `${val.toFixed(idx === 0 ? 0 : 1)} ${units[idx]}`;
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}
