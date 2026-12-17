import { afterEach, describe, expect, it, vi } from "vitest";
import { CheeseHttpClient } from "./httpClient.js";

describe("CheeseHttpClient media upload & download", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("uploads via single PUT with Idempotency-Key and resolves relative thumbnail download URL", async () => {
    const calls: Array<{ url: string; method: string; headers: Record<string, string> }> = [];
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input);
        const method = init?.method || "GET";
        const headers = (init?.headers as Record<string, string>) || {};
        calls.push({ url, method, headers });

        if (url.endsWith("/api/im/media/uploads")) {
          return new Response(
            JSON.stringify({
              mediaId: "med_web_1",
              uploadId: "upl_web_1",
              uploadMode: "PUT",
              uploadUrl: "/api/im/media/local-transfer/put-tok-1",
              httpMethod: "PUT",
              headers: { "Content-Type": "image/png" },
              expiresAtMs: Date.now() + 60_000,
            }),
            { status: 200 },
          );
        }
        if (url.endsWith("/api/im/media/local-transfer/put-tok-1")) {
          return new Response(null, { status: 200, headers: { ETag: '"etag-1"' } });
        }
        if (url.endsWith("/api/im/media/uploads/upl_web_1/complete")) {
          return new Response(
            JSON.stringify({
              media: {
                mediaId: "med_web_1",
                ownerId: "alice",
                mediaType: "IMAGE",
                fileName: "cat.png",
                mimeType: "image/png",
                fileSize: 12,
                status: "AVAILABLE",
                createdAt: 1,
                updatedAt: 2,
              },
              attachmentToken: "signed-att-tok",
            }),
            { status: 200 },
          );
        }
        if (url.includes("/api/im/media/med_web_1/download?variant=thumbnail")) {
          return new Response(
            JSON.stringify({
              mediaId: "med_web_1",
              allowed: true,
              downloadUrl: "/api/im/media/local-transfer/get-thumb-1",
              expiresAtMs: Date.now() + 60_000,
            }),
            { status: 200 },
          );
        }
        return new Response("not found", { status: 404 });
      }),
    );

    const client = new CheeseHttpClient("https://api.cheeseim.test");
    const blob = new Blob([new Uint8Array([0x89, 0x50, 0x4e, 0x47, 1, 2, 3, 4])], {
      type: "image/png",
    }) as Blob & { name?: string };
    blob.name = "cat.png";

    const completed = await client.uploadMediaFile("im-tok", blob, "IMAGE");
    expect(completed.media.mediaId).toBe("med_web_1");
    expect(completed.attachmentToken).toBe("signed-att-tok");
    expect(calls[0].headers["Idempotency-Key"]).toBeTruthy();
    expect(calls[1].url).toBe("https://api.cheeseim.test/api/im/media/local-transfer/put-tok-1");
    expect(calls[1].headers.Authorization).toBeUndefined();

    const grant = await client.createMediaDownloadGrant("im-tok", "med_web_1", "thumbnail");
    expect(grant.allowed).toBe(true);
    expect(grant.downloadUrl).toBe("https://api.cheeseim.test/api/im/media/local-transfer/get-thumb-1");
  });
});
