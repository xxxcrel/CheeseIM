import {
  ContentType,
  type AttachmentPayload,
  type MediaTypeName,
  type MediaUploadInput,
} from "../types/im.js";

/** 判断消息 ContentType 是否属于富媒体附件类型（IMAGE / VOICE / VIDEO / FILE）。 */
export function isMediaContentType(contentType: number): boolean {
  return (
    contentType === ContentType.IMAGE ||
    contentType === ContentType.VOICE ||
    contentType === ContentType.VIDEO ||
    contentType === ContentType.FILE
  );
}

/** 从富媒体消息文本中解析标准 AttachmentPayload JSON；非附件或格式异常时返回 null。 */
export function parseAttachmentPayload(
  contentType: number,
  rawText: string,
): AttachmentPayload | null {
  if (!isMediaContentType(contentType) || !rawText) {
    return null;
  }
  try {
    const parsed = JSON.parse(rawText) as Partial<AttachmentPayload>;
    if (!parsed || typeof parsed.attachmentId !== "string" || !parsed.attachmentId.trim()) {
      return null;
    }
    return {
      attachmentId: parsed.attachmentId.trim(),
      fileName: typeof parsed.fileName === "string" ? parsed.fileName : undefined,
      mimeType: typeof parsed.mimeType === "string" ? parsed.mimeType : undefined,
      fileSize: typeof parsed.fileSize === "number" ? parsed.fileSize : undefined,
      width: typeof parsed.width === "number" ? parsed.width : undefined,
      height: typeof parsed.height === "number" ? parsed.height : undefined,
      durationMs: typeof parsed.durationMs === "number" ? parsed.durationMs : undefined,
      sha256: typeof parsed.sha256 === "string" ? parsed.sha256 : undefined,
      thumbAttachmentId:
        typeof parsed.thumbAttachmentId === "string" ? parsed.thumbAttachmentId : undefined,
    };
  } catch {
    return null;
  }
}

/** 将富媒体消息渲染为会话列表/引用预览友好摘要，避免透出原始 JSON。 */
export function formatMediaPreview(contentType: number, rawText: string): string {
  switch (contentType) {
    case ContentType.IMAGE:
      return "[图片]";
    case ContentType.VOICE:
      return "[语音]";
    case ContentType.VIDEO:
      return "[视频]";
    case ContentType.FILE: {
      const payload = parseAttachmentPayload(contentType, rawText);
      const name = payload?.fileName?.trim();
      return name ? `[文件] ${name}` : "[文件]";
    }
    default:
      return rawText;
  }
}

/** 根据 Blob/File 对象自动推断目标 MediaType，兼容浏览器与 Node.js。 */
export function inferMediaTypeFromFile(file: MediaUploadInput): MediaTypeName {
  const mime = (file.type || "").toLowerCase();
  if (mime.startsWith("image/")) {
    return "IMAGE";
  }
  if (mime.startsWith("audio/")) {
    return "VOICE";
  }
  if (mime.startsWith("video/")) {
    return "VIDEO";
  }
  const lowerName = (file.name || "").toLowerCase();
  if (/\.(png|jpe?g|gif|webp|bmp)$/.test(lowerName)) {
    return "IMAGE";
  }
  if (/\.(mp3|wav|ogg|m4a|amr|aac)$/.test(lowerName)) {
    return "VOICE";
  }
  if (/\.(mp4|webm|mov|mkv)$/.test(lowerName)) {
    return "VIDEO";
  }
  return "FILE";
}
