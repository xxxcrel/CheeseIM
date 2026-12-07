import { PlatformType } from "../types/im";

export interface ImTokenClaims {
  sub: string;
  did: string;
  pid: number;
  jti?: string;
  iat?: number;
  exp?: number;
}

/**
 * 客户端无密钥解析 HS256 IM Token 的 Payload Claims，用于展示用户身份与设备标识。
 * 签名校验由服务端 postoffice / api-server 负责。
 */
export function decodeImTokenClaims(token: string): ImTokenClaims {
  const trimmed = token.trim();
  const parts = trimmed.split(".");
  if (parts.length !== 3) {
    throw new Error("IM Token 格式无效（需要标准三段式 JWT）");
  }
  const base64 = parts[1].replace(/-/g, "+").replace(/_/g, "/");
  const padded = base64.padEnd(Math.ceil(base64.length / 4) * 4, "=");
  let rawJson: string;
  try {
    const binary = atob(padded);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    rawJson = new TextDecoder("utf-8").decode(bytes);
  } catch {
    throw new Error("IM Token Payload Base64URL 解码失败");
  }
  let parsed: Record<string, unknown>;
  try {
    parsed = JSON.parse(rawJson) as Record<string, unknown>;
  } catch {
    throw new Error("IM Token Payload JSON 解析失败");
  }
  const sub = typeof parsed.sub === "string" ? parsed.sub.trim() : "";
  if (!sub) {
    throw new Error("IM Token 缺少 sub（userId）声明");
  }
  const did = typeof parsed.did === "string" && parsed.did.trim() ? parsed.did.trim() : "web-token";
  const pidRaw = parsed.pid;
  const pid =
    typeof pidRaw === "number" && Number.isFinite(pidRaw)
      ? pidRaw
      : typeof pidRaw === "string" && /^\d+$/.test(pidRaw)
        ? Number(pidRaw)
        : PlatformType.WEB;

  return {
    sub,
    did,
    pid,
    jti: typeof parsed.jti === "string" ? parsed.jti : undefined,
    iat: typeof parsed.iat === "number" ? parsed.iat : undefined,
    exp: typeof parsed.exp === "number" ? parsed.exp : undefined,
  };
}
