export {
  formatMediaPreview,
  inferMediaTypeFromFile,
  isMediaContentType,
  parseAttachmentPayload,
} from "@cheeseim/sdk";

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

/** 读取本地图片文件的像素宽高，用于上传时携带尺寸元信息与消息列表无跳动占位。 */
export function readImageDimensions(
  file: Blob,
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
