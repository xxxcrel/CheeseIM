import { resolvePreviewText } from "../../../i18n/preview/index";
import { formatStructuredMessagePreview } from "../primitives/StructuredPreview";
import { ContentType, type ConversationRecord, type MessageRecord } from "../types/im";
import { parseAttachmentPayload } from "./media";

/**
 * 按消息 ContentType 与撤回标记推断结构化 MessagePreviewType。
 */
export function inferPreviewTypeFromContentType(
  contentType?: number | null,
  revoked?: boolean,
): string | undefined {
  if (revoked || contentType === ContentType.REVOKE_NOTIFY) {
    return "REVOKE";
  }
  switch (contentType) {
    case ContentType.TEXT:
      return "TEXT";
    case ContentType.IMAGE:
      return "IMAGE";
    case ContentType.VOICE:
      return "VOICE";
    case ContentType.VIDEO:
      return "VIDEO";
    case ContentType.FILE:
      return "FILE";
    case ContentType.LOCATION:
      return "LOCATION";
    case ContentType.SYSTEM_NOTIFY:
    case ContentType.GROUP_DISMISSED:
    case ContentType.GROUP_MEMBER_CHANGED:
    case ContentType.FRIEND_REQUEST:
    case ContentType.FRIEND_REQUEST_ACCEPTED:
    case ContentType.FRIEND_REQUEST_REJECTED:
    case ContentType.FRIEND_REQUEST_CANCELLED:
    case ContentType.FORCE_LOGOUT:
      return "SYSTEM";
    default:
      return undefined;
  }
}

/**
 * 按当前语言解析会话列表预览文案；存在 lastMessagePreviewType 时实时走共享 i18n 解析。
 */
export function resolveConversationPreview(
  conv: Pick<
    ConversationRecord,
    "lastMessagePreview" | "lastMessagePreviewType" | "lastMessageSenderId"
  >,
  locale?: string | null,
  selfUserId?: string | null,
): string {
  const previewType = conv.lastMessagePreviewType?.trim().toUpperCase();
  const rawFallback = conv.lastMessagePreview?.trim() ?? "";
  const fallbackText = formatStructuredMessagePreview(rawFallback);
  if (!previewType) {
    return fallbackText;
  }
  const isSelf = conv.lastMessageSenderId
    ? Boolean(selfUserId && conv.lastMessageSenderId === selfUserId)
    : /^(你撤回了一条消息|You recalled a message)$/i.test(rawFallback);

  return resolvePreviewText({
    previewType,
    isSelf,
    locale,
    fallbackText,
  });
}

/**
 * 按当前语言解析单条消息预览文案（用于历史摘要、系统通知、位置消息、引用回复等）。
 */
export function resolveMessagePreview(
  msg: Pick<
    MessageRecord,
    "contentType" | "text" | "revoked" | "senderId" | "senderName" | "revokeOperatorUserId" | "previewType"
  >,
  locale?: string | null,
  selfUserId?: string | null,
): string {
  const previewType =
    msg.previewType?.trim().toUpperCase() ||
    inferPreviewTypeFromContentType(msg.contentType, msg.revoked);

  if (!previewType || previewType === "TEXT") {
    return formatStructuredMessagePreview(msg.text?.trim() ?? "", msg.senderName);
  }

  const operatorId = msg.revokeOperatorUserId || msg.senderId;
  const isSelf = Boolean(selfUserId && operatorId && operatorId === selfUserId);

  let fallbackText = msg.text ?? "";
  if (previewType === "FILE") {
    const attachment = parseAttachmentPayload(msg.contentType, msg.text);
    const fileName = attachment?.fileName?.trim();
    if (fileName) {
      fallbackText = `[File] ${fileName}`;
    }
  }

  return resolvePreviewText({
    previewType,
    isSelf,
    locale,
    fallbackText,
  });
}
