import { ContentType, type AttachmentPayload, type MediaTypeName } from "../types/im";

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

/** 将字节数格式化为易读大小（B / KB / MB / GB）。 */
export function formatFileSize(bytes?: number): string {
  if (bytes == null || !Number.isFinite(bytes) || bytes < 0) {
    return "";
  }
  if (bytes < 1024) {
    return `${bytes} B`;
  }
  if (bytes < 1024 * 1024) {
    return `${(bytes / 1024).toFixed(1)} KB`;
  }
  if (bytes < 1024 * 1024 * 1024) {
    return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  }
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

/** 根据浏览器 File 对象自动推断目标 MediaType。 */
export function inferMediaTypeFromFile(file: File): MediaTypeName {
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

/** 读取本地图片文件的像素宽高，用于上传时携带尺寸元信息与消息列表无跳动占位。 */
export function readImageDimensions(
  file: File,
): Promise<{ width: number; height: number } | null> {
  if (typeof window === "undefined" || typeof URL === "undefined" || !file.type.startsWith("image/")) {
    return Promise.resolve(null);
  }
  return new Promise((resolve) => {
    const objectUrl = URL.createObjectURL(file);
    const img = new Image();
    img.onload = () => {
      URL.revokeObjectURL(objectUrl);
      if (img.naturalWidth > 0 && img.naturalHeight > 0) {
        resolve({ width: img.naturalWidth, height: img.naturalHeight });
      } else {
        resolve(null);
      }
    };
    img.onerror = () => {
      URL.revokeObjectURL(objectUrl);
      resolve(null);
    };
    img.src = objectUrl;
  });
}
