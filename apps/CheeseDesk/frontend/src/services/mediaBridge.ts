import { Call } from "@wailsio/runtime";
import type { MediaTypeName, MediaVariantName } from "@cheeseim/ui";

const CHAT_SERVICE_PREFIX = "github.com/cheeseim/cheesedesk/internal/service.ChatService";

/**
 * CheeseDesk 富媒体 Wails 运行时桥接层：经 Go Core (sdks/go) 执行对象存储直传与短期下载授权，
 * 遵守前端不直连服务端与不手改 frontend/bindings 自动生成文件的边界约束。
 */
export async function deskSendMediaBytes(
  conversationId: string,
  fileName: string,
  mimeType: string,
  mediaType: MediaTypeName,
  dataBase64: string,
  width = 0,
  height = 0,
): Promise<unknown> {
  return Call.ByName(
    `${CHAT_SERVICE_PREFIX}.SendMediaBytes`,
    conversationId,
    fileName,
    mimeType,
    mediaType,
    dataBase64,
    width,
    height,
  );
}

export async function deskGetMediaDownloadUrl(
  mediaId: string,
  variant: MediaVariantName = "original",
): Promise<string | null> {
  const url = await Call.ByName(`${CHAT_SERVICE_PREFIX}.GetMediaDownloadURL`, mediaId, variant);
  return typeof url === "string" && url.trim() ? url.trim() : null;
}

export async function deskBatchGetMediaDownloadUrls(
  mediaIds: string[],
  variant: MediaVariantName = "thumbnail",
): Promise<Record<string, string>> {
  if (mediaIds.length === 0) {
    return {};
  }
  const result = await Call.ByName(
    `${CHAT_SERVICE_PREFIX}.BatchGetMediaDownloadURLs`,
    mediaIds,
    variant,
  );
  if (!result || typeof result !== "object") {
    return {};
  }
  return result as Record<string, string>;
}

/** 将浏览器 File 读取为标准 Base64 字符串以交由 Go Core 上传。 */
export async function fileToBase64(file: File): Promise<string> {
  const buffer = await file.arrayBuffer();
  const bytes = new Uint8Array(buffer);
  const chunkSize = 0x8000;
  let binary = "";
  for (let i = 0; i < bytes.length; i += chunkSize) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunkSize));
  }
  return btoa(binary);
}
