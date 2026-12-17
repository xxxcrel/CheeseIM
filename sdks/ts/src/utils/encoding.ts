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
 * 跨运行时 Base64 解码为字节数组，兼容浏览器 atob 与 Node.js Buffer。
 */
export function decodeBase64ToBytes(base64: string): Uint8Array {
  const normalized = base64.replace(/-/g, "+").replace(/_/g, "/");
  const padLen = (4 - (normalized.length % 4)) % 4;
  const padded = normalized + "=".repeat(padLen);

  if (typeof globalThis.atob === "function") {
    const binary = globalThis.atob(padded);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    return bytes;
  }

  const BufferCtor = (globalThis as { Buffer?: { from(input: string, encoding: string): Uint8Array } }).Buffer;
  if (BufferCtor) {
    const buf = BufferCtor.from(padded, "base64");
    return new Uint8Array(buf.buffer, buf.byteOffset, buf.byteLength);
  }

  throw new Error("当前运行时不支持 Base64 解码");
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
      return decodeUtf8(decodeBase64ToBytes(trimmed));
    } catch {
      return raw;
    }
  }
  return raw;
}

export function generateId(prefix: string): string {
  const rand =
    typeof globalThis.crypto !== "undefined" && typeof globalThis.crypto.randomUUID === "function"
      ? globalThis.crypto.randomUUID().replace(/-/g, "").slice(0, 12)
      : Math.random().toString(36).slice(2, 14);
  return `${prefix}-${Date.now().toString(36)}-${rand}`;
}
