import errorCatalogJson from "../../../../contracts/errors/error-codes.json";
import enUSMessages from "./en-US.json";
import zhCNMessages from "./zh-CN.json";

export type AppLocale = "zh-CN" | "en-US";

export type ErrorTransportKind = "platform" | "network" | "non_json" | "unknown";

export interface ErrorFieldDetail {
  field: string;
  code: string;
}

export interface StructuredErrorInfo {
  code?: number;
  errorName?: string;
  errorKey?: string;
  requestId?: string;
  httpStatus?: number;
  trustedMessage?: string;
  kind?: ErrorTransportKind;
  fallbackKey?: string;
  fieldErrors?: ErrorFieldDetail[];
}

export type ErrorMessageTable = Record<string, string>;
export type ErrorMessageTables = Partial<Record<AppLocale, ErrorMessageTable>>;

interface ErrorCatalogRow {
  code: number;
  name: string;
  action: string;
}

const CODE_TO_KEY = new Map<number, string>(
  (errorCatalogJson as ErrorCatalogRow[]).map((row) => [row.code, row.name]),
);

export const DEFAULT_ERROR_TABLES: Record<AppLocale, ErrorMessageTable> = {
  "zh-CN": zhCNMessages,
  "en-US": enUSMessages,
};

const HARDCODED_FALLBACK_GENERIC = "Operation failed. Please try again.";
const HARDCODED_FALLBACK_UNKNOWN = "Request failed. Please verify the result and try again.";
const HARDCODED_FALLBACK_NETWORK =
  "Network connection is unavailable. Please check your network and try again.";
const HARDCODED_FALLBACK_PROXY =
  "Service gateway returned an unexpected response. Please try again later.";

/**
 * 规范化应用语言标签，仅支持 zh-CN 与 en-US，默认回退为 zh-CN。
 */
export function normalizeAppLocale(raw?: string | null): AppLocale {
  if (!raw) return "zh-CN";
  const lower = raw.trim().toLowerCase();
  if (lower === "en" || lower.startsWith("en-")) {
    return "en-US";
  }
  return "zh-CN";
}

/**
 * 按公共数字错误码查询稳定语言包键；未知码返回空字符串。
 */
export function lookupErrorKeyByCode(code?: number | null): string {
  if (typeof code !== "number" || !Number.isInteger(code) || code < 0) {
    return "";
  }
  return CODE_TO_KEY.get(code) ?? "";
}

function isSyntheticTransportMessage(message: string, code?: number, status?: number): boolean {
  const trimmed = message.trim();
  if (!trimmed) return true;
  if (typeof status === "number" && status > 0 && trimmed === `HTTP ${status}`) {
    return true;
  }
  if (typeof code === "number" && trimmed === `Protocol error (${code})`) {
    return true;
  }
  return false;
}

function isLikelyNetworkError(err: unknown, rawMessage: string): boolean {
  if (typeof TypeError !== "undefined" && err instanceof TypeError) {
    return true;
  }
  if (err && typeof err === "object" && "name" in err) {
    const name = String((err as { name?: unknown }).name ?? "");
    if (name === "AbortError" || name === "TimeoutError") {
      return true;
    }
  }
  const msg = rawMessage.toLowerCase();
  return (
    msg.includes("failed to fetch") ||
    msg.includes("networkerror") ||
    msg.includes("load failed") ||
    msg.includes("econnrefused") ||
    msg.includes("enotfound") ||
    msg.includes("etimedout") ||
    msg.includes("err_network") ||
    msg.includes("websocket is not connected") ||
    msg.includes("connection refused") ||
    msg.includes("network") ||
    msg.includes("timeout") ||
    msg.includes("timed out")
  );
}

function parseFieldErrors(raw: unknown): ErrorFieldDetail[] | undefined {
  if (!Array.isArray(raw)) return undefined;
  const items = raw
    .filter(
      (item): item is Record<string, unknown> =>
        Boolean(item) && typeof item === "object" && !Array.isArray(item),
    )
    .map((item) => ({
      field: typeof item.field === "string" ? item.field : "",
      code: typeof item.code === "string" ? item.code : "",
    }))
    .filter((item) => item.field || item.code);
  return items.length > 0 ? items : undefined;
}

function fromStructuredRecord(
  obj: Record<string, unknown>,
  fallbackKey?: string,
): StructuredErrorInfo | null {
  const hasCode = typeof obj.code === "number" && Number.isInteger(obj.code);
  const hasStatus = typeof obj.status === "number" && Number.isInteger(obj.status);
  const hasHttpStatus = typeof obj.httpStatus === "number" && Number.isInteger(obj.httpStatus);
  const hasKind = typeof obj.kind === "string" && obj.kind.length > 0;
  const hasRequestId = typeof obj.requestId === "string" && obj.requestId.length > 0;
  const name = typeof obj.name === "string" ? obj.name : "";
  const isSdkOrBridgeError =
    name === "HttpApiError" ||
    name === "WsCommandError" ||
    name === "OpsApiError" ||
    hasCode ||
    hasKind ||
    hasHttpStatus ||
    hasRequestId;

  if (!isSdkOrBridgeError) {
    return null;
  }

  const code = hasCode ? (obj.code as number) : 0;
  const httpStatus = hasHttpStatus
    ? (obj.httpStatus as number)
    : hasStatus
      ? (obj.status as number)
      : undefined;
  const requestId = typeof obj.requestId === "string" ? obj.requestId.trim() : "";
  const errorName =
    typeof obj.errorName === "string" && obj.errorName.trim()
      ? obj.errorName.trim()
      : code > 0
        ? lookupErrorKeyByCode(code)
        : "";
  const rawMessage = typeof obj.message === "string" ? obj.message.trim() : "";
  const rawTrusted = typeof obj.trustedMessage === "string" ? obj.trustedMessage.trim() : "";
  const fieldErrors = parseFieldErrors(obj.fieldErrors);

  if (obj.kind === "network") {
    return {
      code: 0,
      requestId,
      httpStatus,
      kind: "network",
      fallbackKey: fallbackKey ?? "NETWORK_ERROR",
    };
  }

  if (obj.kind === "non_json" || obj.nonJson === true || (code === 0 && (httpStatus ?? 0) >= 400)) {
    return {
      code: 0,
      requestId,
      httpStatus,
      kind: "non_json",
      fallbackKey: fallbackKey ?? "PROXY_ERROR",
    };
  }

  const candidateTrusted = rawTrusted || rawMessage;
  const trustedMessage =
    candidateTrusted && !isSyntheticTransportMessage(candidateTrusted, code, httpStatus)
      ? candidateTrusted
      : undefined;

  if (code > 0) {
    return {
      code,
      errorName,
      requestId,
      httpStatus,
      trustedMessage,
      kind: "platform",
      fallbackKey,
      fieldErrors,
    };
  }

  return {
    code: 0,
    errorName,
    requestId,
    httpStatus,
    trustedMessage,
    kind: (obj.kind as ErrorTransportKind) || "unknown",
    fallbackKey: fallbackKey ?? "UNKNOWN",
    fieldErrors,
  };
}

/**
 * 从 SDK 异常、OpsApiError、Wails RuntimeError.cause、AppErrorEvent 或网络异常中提取结构化错误元数据。
 */
export function extractStructuredError(
  err: unknown,
  fallbackKey = "GENERIC_ERROR",
): StructuredErrorInfo {
  if (err && typeof err === "object") {
    const asObj = err as Record<string, unknown>;
    if ("cause" in asObj && asObj.cause && typeof asObj.cause === "object") {
      const fromCause = fromStructuredRecord(
        asObj.cause as Record<string, unknown>,
        fallbackKey,
      );
      if (fromCause) {
        return fromCause;
      }
    }
    const direct = fromStructuredRecord(asObj, fallbackKey);
    if (direct) {
      return direct;
    }
  }

  const rawMessage =
    err instanceof Error ? err.message.trim() : typeof err === "string" ? err.trim() : "";

  if (isLikelyNetworkError(err, rawMessage)) {
    return {
      code: 0,
      kind: "network",
      fallbackKey: "NETWORK_ERROR",
    };
  }

  return {
    code: 0,
    kind: "unknown",
    trustedMessage: rawMessage || undefined,
    fallbackKey,
  };
}

function lookupTableValue(
  table: ErrorMessageTable | undefined,
  key: string,
): string | undefined {
  if (!table || !key) return undefined;
  const val = table[key];
  return typeof val === "string" && val.trim().length > 0 ? val.trim() : undefined;
}

function resolveLocalGenericFallback(
  locale: AppLocale,
  info: StructuredErrorInfo,
  tables: ErrorMessageTables,
): string {
  const currentTable = tables[locale];
  const enTable = tables["en-US"];

  const genericKey =
    info.kind === "network"
      ? "NETWORK_ERROR"
      : info.kind === "non_json"
        ? "PROXY_ERROR"
        : typeof info.code === "number" && info.code > 0
          ? "UNKNOWN"
          : info.fallbackKey || "GENERIC_ERROR";

  return (
    lookupTableValue(currentTable, genericKey) ??
    lookupTableValue(enTable, genericKey) ??
    lookupTableValue(currentTable, "GENERIC_ERROR") ??
    lookupTableValue(enTable, "GENERIC_ERROR") ??
    (info.kind === "network"
      ? HARDCODED_FALLBACK_NETWORK
      : info.kind === "non_json"
        ? HARDCODED_FALLBACK_PROXY
        : typeof info.code === "number" && info.code > 0
          ? HARDCODED_FALLBACK_UNKNOWN
          : HARDCODED_FALLBACK_GENERIC)
  );
}

/**
 * 严格按「当前语言 → en-US → 可信平台安全提示 → 本地通用错误」顺序解析错误展示文案。
 */
export function resolveErrorMessage(
  localeInput: AppLocale | string | undefined,
  info: StructuredErrorInfo,
  customTables?: ErrorMessageTables,
): string {
  const locale = normalizeAppLocale(localeInput);
  const tables: ErrorMessageTables = {
    "zh-CN": customTables?.["zh-CN"] ?? DEFAULT_ERROR_TABLES["zh-CN"],
    "en-US": customTables?.["en-US"] ?? DEFAULT_ERROR_TABLES["en-US"],
  };

  const catalogKey =
    typeof info.code === "number" && info.code > 0 ? lookupErrorKeyByCode(info.code) : "";
  const key =
    info.kind === "network"
      ? "NETWORK_ERROR"
      : info.kind === "non_json"
        ? "PROXY_ERROR"
        : info.errorKey || catalogKey || info.errorName || "";

  const currentLocalized = lookupTableValue(tables[locale], key);
  if (currentLocalized) {
    return currentLocalized;
  }

  const enLocalized = lookupTableValue(tables["en-US"], key);
  if (enLocalized) {
    return enLocalized;
  }

  if (info.trustedMessage && info.trustedMessage.trim()) {
    return info.trustedMessage.trim();
  }

  return resolveLocalGenericFallback(locale, info, tables);
}

/**
 * 渲染面向 UI 的完整错误提示；保留未知数字码、HTTP 状态与 requestId 以便诊断与语言切换重渲染。
 */
export function formatErrorDisplay(
  localeInput: AppLocale | string | undefined,
  info: StructuredErrorInfo,
  customTables?: ErrorMessageTables,
): string {
  const message = resolveErrorMessage(localeInput, info, customTables);
  const metaParts: string[] = [];
  const hasKnownKey =
    typeof info.code === "number" && info.code > 0 && Boolean(lookupErrorKeyByCode(info.code));

  if (typeof info.code === "number" && info.code > 0 && !hasKnownKey) {
    metaParts.push(`code=${info.code}`);
  }
  if (typeof info.httpStatus === "number" && info.httpStatus >= 400 && info.kind === "non_json") {
    metaParts.push(`HTTP ${info.httpStatus}`);
  }
  if (info.requestId) {
    metaParts.push(`requestId=${info.requestId}`);
  }

  if (metaParts.length === 0) {
    return message;
  }
  return `${message} (${metaParts.join(", ")})`;
}
