import { beforeEach, describe, expect, it } from "vitest";
import {
  DEFAULT_ERROR_TABLES,
  extractStructuredError,
  formatErrorDisplay,
} from "../../../../shared/i18n/errors/index";
import { useDeskStore } from "./deskStore";

describe("T9 CheeseDesk Go-to-frontend error bridge & locale switching", () => {
  beforeEach(() => {
    useDeskStore.setState({
      preferences: {
        ...useDeskStore.getState().preferences,
        locale: "zh-CN",
      },
      toast: null,
      connectionState: "connected",
      reconnectAttempts: 0,
    });
  });

  it("extracts numeric code and requestId from Wails RuntimeError.cause", () => {
    const wailsRuntimeErr = Object.assign(new Error("im error code=1501"), {
      name: "RuntimeError",
      cause: {
        code: 1501,
        errorName: "MESSAGE_REVOKE_WINDOW_EXPIRED",
        requestId: "desk-req-1501",
        httpStatus: 409,
        kind: "platform",
        message: "Message can no longer be recalled because the time limit has expired.",
      },
    });

    useDeskStore.getState().showErrorToast?.(wailsRuntimeErr);
    const toast = useDeskStore.getState().toast;
    expect(toast?.error?.code).toBe(1501);
    expect(toast?.error?.requestId).toBe("desk-req-1501");
    expect(toast?.text).toContain(DEFAULT_ERROR_TABLES["zh-CN"].MESSAGE_REVOKE_WINDOW_EXPIRED);

    // 切换语言后无需重连即可直接按新语言重新渲染
    useDeskStore.setState({
      preferences: {
        ...useDeskStore.getState().preferences,
        locale: "en-US",
      },
    });
    const reRendered = formatErrorDisplay(
      useDeskStore.getState().preferences.locale,
      useDeskStore.getState().toast!.error!,
    );
    expect(reRendered).toContain(DEFAULT_ERROR_TABLES["en-US"].MESSAGE_REVOKE_WINDOW_EXPIRED);
    expect(reRendered).toContain("requestId=desk-req-1501");
  });

  it("handles unknown numeric code, offline network cause, and non-JSON proxy cause", () => {
    const unknown = extractStructuredError({
      cause: { code: 9999, requestId: "desk-9999", kind: "platform" },
    });
    expect(unknown.code).toBe(9999);
    expect(formatErrorDisplay("zh-CN", unknown)).toContain("code=9999");
    expect(formatErrorDisplay("en-US", unknown)).toContain(DEFAULT_ERROR_TABLES["en-US"].UNKNOWN);

    const offline = extractStructuredError({ cause: { kind: "network" } });
    expect(formatErrorDisplay("zh-CN", offline)).toBe(DEFAULT_ERROR_TABLES["zh-CN"].NETWORK_ERROR);
    expect(formatErrorDisplay("en-US", offline)).toBe(DEFAULT_ERROR_TABLES["en-US"].NETWORK_ERROR);

    const nonJson = extractStructuredError({
      cause: { code: 0, httpStatus: 502, requestId: "gw-502", kind: "non_json" },
    });
    expect(formatErrorDisplay("zh-CN", nonJson)).toContain(DEFAULT_ERROR_TABLES["zh-CN"].PROXY_ERROR);
    expect(formatErrorDisplay("en-US", nonJson)).toContain("HTTP 502");
  });
});
