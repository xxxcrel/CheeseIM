import { ChatType, ReceiveOption, type ThemeMode, type UIPreferences } from "../types/im";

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

/**
 * 按 CheeseIM 规范构造会话 ID（仅允许 s:/g:/n:/ng: 前缀）。
 */
export function buildDirectConversationId(userA: string, userB: string): string {
  const a = userA.trim();
  const b = userB.trim();
  return a <= b ? `s:${a}:${b}` : `s:${b}:${a}`;
}

export function buildGroupConversationId(groupId: string): string {
  return `g:${groupId.trim()}`;
}

export function deriveConversationIdFromMessage(
  selfUserId: string,
  chatType: number,
  senderId: string,
  receiverId: string,
  groupId: string,
): string {
  if (chatType === ChatType.NOTIFICATION) {
    return groupId ? `ng:${groupId.trim()}` : `n:${(receiverId || selfUserId).trim()}`;
  }
  if (chatType === ChatType.GROUP || groupId) {
    return buildGroupConversationId(groupId || receiverId);
  }
  const peerId = senderId === selfUserId ? receiverId : senderId;
  return buildDirectConversationId(selfUserId, peerId);
}

/**
 * 判断会话是否为系统/个人通知轨（n:/ng: 或 notification 标志）。
 */
export function isNotificationConversation(conv: {
  conversationId: string;
  conversationType?: number;
  kind?: string;
  notification?: boolean;
}): boolean {
  const id = conv.conversationId || "";
  return (
    Boolean(conv.notification) ||
    conv.kind === "notification" ||
    conv.conversationType === ChatType.NOTIFICATION ||
    id.startsWith("n:") ||
    id.startsWith("ng:")
  );
}

/**
 * 判断消息是否为系统/好友/群组事件通知载荷（非用户可读聊天消息）。
 */
export function isNotificationMessage(msg: {
  chatType?: number;
  contentType?: number;
  options?: { notification?: boolean };
  attributes?: Record<string, string>;
  text?: string;
}): boolean {
  if (msg.chatType === ChatType.NOTIFICATION) return true;
  if (msg.options?.notification) return true;
  if (typeof msg.contentType === "number" && msg.contentType >= 201) return true;
  if (msg.attributes?.notificationType) return true;
  if (msg.text && isRawNotificationJson(msg.text)) return true;
  return false;
}

export function isRawNotificationJson(text: string): boolean {
  const trimmed = text.trim();
  if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return false;
  return trimmed.includes('"recipientUserId"') && trimmed.includes('"actorUserId"');
}

export function deriveTargetFromConversationId(
  conversationId: string,
  selfUserId: string,
): { chatType: number; targetId: string; kind: "direct" | "group" | "notification" } {
  if (conversationId.startsWith("g:")) {
    return { chatType: ChatType.GROUP, targetId: conversationId.slice(2), kind: "group" };
  }
  if (conversationId.startsWith("ng:")) {
    return { chatType: ChatType.NOTIFICATION, targetId: conversationId.slice(3), kind: "notification" };
  }
  if (conversationId.startsWith("n:")) {
    return { chatType: ChatType.NOTIFICATION, targetId: conversationId.slice(2), kind: "notification" };
  }
  if (conversationId.startsWith("s:")) {
    const parts = conversationId.slice(2).split(":");
    if (parts.length === 2) {
      const targetId = parts[0] === selfUserId ? parts[1] : parts[0];
      return { chatType: ChatType.PRIVATE, targetId, kind: "direct" };
    }
  }
  return { chatType: ChatType.PRIVATE, targetId: conversationId, kind: "direct" };
}

const textDecoder = new TextDecoder("utf-8");
const textEncoder = new TextEncoder();

export function encodeUtf8(text: string): Uint8Array {
  return textEncoder.encode(text);
}

export function decodeUtf8(bytes: Uint8Array): string {
  if (!bytes || bytes.length === 0) return "";
  return textDecoder.decode(bytes);
}

/**
 * 解码 HTTP 响应中的消息内容（Jackson 将 byte[] 序列化为 Base64 字符串；兼容直接 UTF-8 文本）。
 */
export function decodeMessageContentPayload(raw: string | Uint8Array | null | undefined): string {
  if (!raw) return "";
  if (raw instanceof Uint8Array) {
    return decodeUtf8(raw);
  }
  const trimmed = raw.trim();
  if (!trimmed) return "";
  if (/^[A-Za-z0-9+/]+={0,2}$/.test(trimmed) && trimmed.length % 4 === 0) {
    try {
      const binary = atob(trimmed);
      const bytes = new Uint8Array(binary.length);
      for (let i = 0; i < binary.length; i++) {
        bytes[i] = binary.charCodeAt(i);
      }
      return decodeUtf8(bytes);
    } catch {
      return raw;
    }
  }
  return raw;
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
