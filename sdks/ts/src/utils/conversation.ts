import { ChatType } from "../types/im.js";

/**
 * 按 CheeseIM 规范构造单聊会话 ID（仅允许 s:/g:/n:/ng: 前缀）。
 */
export function buildDirectConversationId(userA: string, userB: string): string {
  const a = userA.trim();
  const b = userB.trim();
  return a <= b ? `s:${a}:${b}` : `s:${b}:${a}`;
}

/**
 * 判断会话 ID 是否为规范单聊会话（s:<min>:<max>）。
 */
export function isCanonicalDirectConversationId(
  conversationId: string,
  selfUserId?: string,
): boolean {
  if (!conversationId || !conversationId.startsWith("s:")) {
    return false;
  }
  const parts = conversationId.split(":");
  if (parts.length !== 3) {
    return false;
  }
  const [, a, b] = parts;
  if (!a || !b || a.trim() !== a || b.trim() !== b) {
    return false;
  }
  if (a > b) {
    return false;
  }
  if (selfUserId && a !== selfUserId && b !== selfUserId) {
    return false;
  }
  return true;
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
