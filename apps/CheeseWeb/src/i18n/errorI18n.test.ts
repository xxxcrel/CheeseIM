import { beforeEach, describe, expect, it } from "vitest";
import { HttpApiError, WsCommandError } from "@cheeseim/sdk";
import {
  DEFAULT_ERROR_TABLES,
  extractStructuredError,
  formatErrorDisplay,
  lookupErrorKeyByCode,
  resolveErrorMessage,
} from "@cheeseim/ui";
import errorCatalog from "../../../../contracts/errors/error-codes.json";
import enUS from "../../../../apps/shared/i18n/errors/en-US.json";
import zhCN from "../../../../apps/shared/i18n/errors/zh-CN.json";
import { useWebStore } from "../store/webStore";

describe("T9 shared error i18n & CheeseWeb adaptation", () => {
  beforeEach(() => {
    useWebStore.setState({
      preferences: {
        ...useWebStore.getState().preferences,
        locale: "zh-CN",
      },
      toast: null,
      reconnectAttempts: 0,
      connectionState: "connected",
    });
  });

  it("covers all 36 contract error codes and required fallback keys in both en-US and zh-CN", () => {
    expect(errorCatalog).toHaveLength(36);
    for (const entry of errorCatalog) {
      expect(lookupErrorKeyByCode(entry.code)).toBe(entry.name);
      expect((enUS as Record<string, string>)[entry.name]?.trim().length).toBeGreaterThan(0);
      expect((zhCN as Record<string, string>)[entry.name]?.trim().length).toBeGreaterThan(0);
    }
    for (const key of ["UNKNOWN", "NETWORK_ERROR", "PROXY_ERROR", "GENERIC_ERROR", "FAILED_MESSAGE_GENERIC"]) {
      expect((enUS as Record<string, string>)[key]?.trim().length).toBeGreaterThan(0);
      expect((zhCN as Record<string, string>)[key]?.trim().length).toBeGreaterThan(0);
    }
  });

  it("follows exact fallback order: current locale -> en-US -> trusted platform message -> local generic", () => {
    const customTables = {
      "zh-CN": {
        GENERIC_ERROR: "本地通用错误",
        ONLY_ZH: "仅中文",
      },
      "en-US": {
        GENERIC_ERROR: "Local generic error",
        ONLY_EN: "English fallback message",
      },
    };

    expect(
      resolveErrorMessage("zh-CN", { errorKey: "ONLY_ZH", trustedMessage: "Server safe hint" }, customTables),
    ).toBe("仅中文");
    expect(
      resolveErrorMessage("zh-CN", { errorKey: "ONLY_EN", trustedMessage: "Server safe hint" }, customTables),
    ).toBe("English fallback message");
    expect(
      resolveErrorMessage("zh-CN", { errorKey: "MISSING_BOTH", trustedMessage: "Server safe hint" }, customTables),
    ).toBe("Server safe hint");
    expect(
      resolveErrorMessage("zh-CN", { errorKey: "MISSING_BOTH" }, customTables),
    ).toBe("本地通用错误");
  });

  it("retains code and requestId on HttpApiError / WsCommandError and re-renders on locale toggle without reconnecting", () => {
    const wsErr = new WsCommandError(1501, "Server revoke expired", "req-ws-1501");
    useWebStore.getState().showErrorToast?.(wsErr);

    const toastZh = useWebStore.getState().toast;
    expect(toastZh?.error?.code).toBe(1501);
    expect(toastZh?.error?.requestId).toBe("req-ws-1501");
    expect(toastZh?.text).toContain(DEFAULT_ERROR_TABLES["zh-CN"].MESSAGE_REVOKE_WINDOW_EXPIRED);

    // 切换语言无需重连即可按保存的错误码重新渲染
    useWebStore.getState().updatePreferences({ locale: "en-US" });
    const stateAfter = useWebStore.getState();
    expect(stateAfter.connectionState).toBe("connected");
    expect(stateAfter.reconnectAttempts).toBe(0);
    expect(formatErrorDisplay(stateAfter.preferences.locale, stateAfter.toast!.error!)).toContain(
      DEFAULT_ERROR_TABLES["en-US"].MESSAGE_REVOKE_WINDOW_EXPIRED,
    );

    const httpErr = new HttpApiError(403, "Denied", { code: 1012, requestId: "req-http-1012" });
    useWebStore.getState().showErrorToast?.(httpErr);
    expect(useWebStore.getState().toast?.error?.code).toBe(1012);
    expect(useWebStore.getState().toast?.error?.httpStatus).toBe(403);
    expect(useWebStore.getState().toast?.text).toContain(DEFAULT_ERROR_TABLES["en-US"].ACCESS_DENIED);
  });

  it("handles unknown codes, network failures, non-JSON proxy errors, and historical failed messages", () => {
    const unknownInfo = extractStructuredError(
      new WsCommandError(9999, "Protocol error (9999)", "req-9999"),
    );
    expect(unknownInfo.code).toBe(9999);
    expect(unknownInfo.requestId).toBe("req-9999");
    expect(formatErrorDisplay("zh-CN", unknownInfo)).toContain("code=9999");
    expect(formatErrorDisplay("zh-CN", unknownInfo)).toContain("requestId=req-9999");
    expect(formatErrorDisplay("zh-CN", unknownInfo)).toContain(DEFAULT_ERROR_TABLES["zh-CN"].UNKNOWN);
    expect(formatErrorDisplay("en-US", unknownInfo)).toContain(DEFAULT_ERROR_TABLES["en-US"].UNKNOWN);

    const networkInfo = extractStructuredError(new TypeError("Failed to fetch"));
    expect(networkInfo.kind).toBe("network");
    expect(resolveErrorMessage("zh-CN", networkInfo)).toBe(DEFAULT_ERROR_TABLES["zh-CN"].NETWORK_ERROR);
    expect(resolveErrorMessage("en-US", networkInfo)).toBe(DEFAULT_ERROR_TABLES["en-US"].NETWORK_ERROR);

    const proxyInfo = extractStructuredError(
      new HttpApiError(502, "HTTP 502", { code: 0, requestId: "gw-502" }),
    );
    expect(proxyInfo.kind).toBe("non_json");
    expect(formatErrorDisplay("zh-CN", proxyInfo)).toContain(DEFAULT_ERROR_TABLES["zh-CN"].PROXY_ERROR);
    expect(formatErrorDisplay("en-US", proxyInfo)).toContain("HTTP 502");

    // 历史失败消息无错误码时使用通用提示，不解析文本还原码值
    expect(resolveErrorMessage("zh-CN", { fallbackKey: "FAILED_MESSAGE_GENERIC" })).toBe(
      DEFAULT_ERROR_TABLES["zh-CN"].FAILED_MESSAGE_GENERIC,
    );
    expect(resolveErrorMessage("en-US", { fallbackKey: "FAILED_MESSAGE_GENERIC" })).toBe(
      DEFAULT_ERROR_TABLES["en-US"].FAILED_MESSAGE_GENERIC,
    );
  });
});
