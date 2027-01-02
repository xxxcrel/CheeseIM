import { describe, expect, it, vi } from "vitest";
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";

vi.mock("vscode", () => ({
  Disposable: class {
    constructor(private readonly fn: () => void) {}
    dispose() {
      this.fn();
    }
  },
  workspace: {
    workspaceFolders: [],
  },
}));

import { AgentDaemonClient } from "../../src/host/agentDaemonClient";

describe("AgentDaemonClient", () => {
  it("reads runtime.json and reuses a healthy daemon without spawning", async () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "cheeseim-agent-cli-"));
    const runtimeFile = path.join(tmpDir, "runtime.json");
    fs.writeFileSync(
      runtimeFile,
      JSON.stringify({
        pid: 1234,
        hostKind: "cheesedesk",
        addr: "127.0.0.1:45678",
        authToken: "tok-test-123",
        startedAt: 1000,
        heartbeatAt: 2000,
      }),
      "utf8",
    );

    const fetchFn = vi.fn(async (url: string) => {
      if (url.endsWith("/v1/health")) {
        return { ok: true, status: 200, json: async () => ({ ok: true }) } as Response;
      }
      if (url.endsWith("/v1/agents/detect")) {
        return {
          ok: true,
          status: 200,
          json: async () => [{ id: "agy", label: "Antigravity", present: true }],
        } as Response;
      }
      return { ok: false, status: 404, text: async () => "not found" } as Response;
    });

    try {
      const client = new AgentDaemonClient({
        runtimeFile,
        fetchFn: fetchFn as unknown as typeof fetch,
      });

      const info = await client.ensureConnected(false);
      expect(info?.hostKind).toBe("cheesedesk");
      expect(info?.addr).toBe("127.0.0.1:45678");

      const engines = await client.detectEngines();
      expect(engines).toEqual([{ id: "agy", label: "Antigravity", present: true }]);
      expect(fetchFn).toHaveBeenCalledWith(
        "http://127.0.0.1:45678/v1/health",
        expect.objectContaining({
          headers: { Authorization: "Bearer tok-test-123" },
        }),
      );
      client.dispose();
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  it("rejects non-loopback runtime.json addresses", () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "cheeseim-agent-bad-"));
    const runtimeFile = path.join(tmpDir, "runtime.json");
    fs.writeFileSync(
      runtimeFile,
      JSON.stringify({
        pid: 999,
        hostKind: "cheeseagentd",
        addr: "0.0.0.0:9999",
        authToken: "tok",
      }),
      "utf8",
    );
    try {
      const client = new AgentDaemonClient({ runtimeFile });
      expect(client.readRuntimeFile()).toBeNull();
      client.dispose();
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });
});
