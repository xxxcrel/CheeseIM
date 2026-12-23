import { describe, expect, it } from "vitest";
import {
  DEFAULT_ERROR_TABLES,
  extractStructuredError,
  formatErrorDisplay,
} from "../../shared/i18n/errors/index";
import { OpsApiError, parseOpsErrorResponse } from "./api";

describe("T9 CheeseOps OpsErrorResponse & error i18n", () => {
  it("parses OpsErrorResponse retaining HTTP status, code, requestId, and fieldErrors", async () => {
    const resp = new Response(
      JSON.stringify({
        code: 1001,
        message: "Invalid request parameters.",
        requestId: "ops-req-1001",
        fieldErrors: [{ field: "ttlSeconds", code: "OUT_OF_RANGE" }],
      }),
      {
        status: 400,
        headers: {
          "Content-Type": "application/json",
          "X-Request-Id": "ops-header-fallback",
        },
      },
    );

    const err = await parseOpsErrorResponse(resp);
    expect(err).toBeInstanceOf(OpsApiError);
    expect(err.status).toBe(400);
    expect(err.code).toBe(1001);
    expect(err.requestId).toBe("ops-req-1001");
    expect(err.fieldErrors).toEqual([{ field: "ttlSeconds", code: "OUT_OF_RANGE" }]);

    const info = extractStructuredError(err);
    expect(formatErrorDisplay("zh-CN", info)).toContain(DEFAULT_ERROR_TABLES["zh-CN"].INVALID_PARAM);
    expect(formatErrorDisplay("zh-CN", info)).toContain("requestId=ops-req-1001");
    expect(formatErrorDisplay("en-US", info)).toContain(DEFAULT_ERROR_TABLES["en-US"].INVALID_PARAM);
  });

  it("handles unknown codes, non-JSON proxy HTML responses without leaking HTML, and network failures", async () => {
    const htmlResp = new Response("<html><body>502 Bad Gateway SECRET_INTERNAL</body></html>", {
      status: 502,
      headers: { "Content-Type": "text/html", "X-Request-Id": "ops-gw-502" },
    });
    const proxyErr = await parseOpsErrorResponse(htmlResp);
    expect(proxyErr.nonJson).toBe(true);
    expect(proxyErr.code).toBe(0);
    expect(proxyErr.status).toBe(502);
    expect(proxyErr.requestId).toBe("ops-gw-502");

    const proxyInfo = extractStructuredError(proxyErr);
    const proxyZh = formatErrorDisplay("zh-CN", proxyInfo);
    expect(proxyZh).toContain(DEFAULT_ERROR_TABLES["zh-CN"].PROXY_ERROR);
    expect(proxyZh).toContain("HTTP 502");
    expect(proxyZh).not.toContain("SECRET_INTERNAL");

    const unknownResp = new Response(
      JSON.stringify({ code: 9999, message: "", requestId: "ops-9999" }),
      { status: 500, headers: { "Content-Type": "application/json" } },
    );
    const unknownInfo = extractStructuredError(await parseOpsErrorResponse(unknownResp));
    expect(formatErrorDisplay("zh-CN", unknownInfo)).toContain("code=9999");
    expect(formatErrorDisplay("en-US", unknownInfo)).toContain(DEFAULT_ERROR_TABLES["en-US"].UNKNOWN);

    const netInfo = extractStructuredError(new TypeError("Failed to fetch"));
    expect(formatErrorDisplay("zh-CN", netInfo)).toBe(DEFAULT_ERROR_TABLES["zh-CN"].NETWORK_ERROR);
    expect(formatErrorDisplay("en-US", netInfo)).toBe(DEFAULT_ERROR_TABLES["en-US"].NETWORK_ERROR);
  });
});
