import { spawn, type ChildProcess } from "node:child_process";
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import * as vscode from "vscode";

export type AgentPermissionMode = "plan" | "ask" | "auto";

export interface RuntimeInfo {
  pid: number;
  hostKind: "cheesedesk" | "cheeseagentd";
  addr: string;
  authToken: string;
  startedAt: number;
  heartbeatAt: number;
}

export interface AcpEngineInfo {
  id: string;
  label: string;
  binary?: string;
  binaryPath?: string;
  present: boolean;
  installHint?: string;
  args?: string[];
}

export interface AgentThreadRecord {
  conversationId: string;
  title: string;
  repoRoot: string;
  worktreePath?: string;
  branchName?: string;
  baseRev?: string;
  activeAgentId: string;
  acpSessionId?: string;
  permissionMode: AgentPermissionMode;
  useWorktree?: boolean;
  archived?: boolean;
}

export interface AgentDaemonEvent {
  type:
    | "turn_started"
    | "text_delta"
    | "thought_delta"
    | "tool_step"
    | "permission_requested"
    | "permission_resolved"
    | "turn_completed"
    | "worktree_changed"
    | "runtime_yielding";
  conversationId?: string;
  taskId?: string;
  seq?: number;
  payload?: Record<string, unknown>;
  ts?: number;
}

const RUNTIME_DIR = path.join(os.homedir(), ".cheeseim", "agents");
const RUNTIME_FILE = path.join(RUNTIME_DIR, "runtime.json");

export interface AgentDaemonClientOptions {
  runtimeFile?: string;
  fetchFn?: typeof fetch;
  logger?: (msg: string) => void;
  daemonBinaryPath?: string;
}

/**
 * CheeseCode 双宿主 ACP 守护进程客户端。
 * 优先复用存活的 CheeseDesk / cheeseagentd，缺失时按需拉起 cheeseagentd 兜底。
 */
export class AgentDaemonClient implements vscode.Disposable {
  private readonly runtimeFile: string;
  private readonly fetchFn: typeof fetch;
  private readonly logger?: (msg: string) => void;
  private readonly daemonBinaryPath?: string;
  private runtime: RuntimeInfo | null = null;
  private spawned: ChildProcess | null = null;
  private ws: WebSocket | null = null;
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  private disposed = false;
  private readonly eventListeners = new Set<(evt: AgentDaemonEvent) => void>();

  constructor(options: AgentDaemonClientOptions = {}) {
    this.runtimeFile = options.runtimeFile ?? RUNTIME_FILE;
    this.fetchFn = options.fetchFn ?? globalThis.fetch.bind(globalThis);
    this.logger = options.logger;
    this.daemonBinaryPath = options.daemonBinaryPath;
  }

  onEvent(listener: (evt: AgentDaemonEvent) => void): vscode.Disposable {
    this.eventListeners.add(listener);
    return new vscode.Disposable(() => {
      this.eventListeners.delete(listener);
    });
  }

  private emit(evt: AgentDaemonEvent): void {
    for (const listener of this.eventListeners) {
      try {
        listener(evt);
      } catch {
        // isolate listener errors
      }
    }
  }

  getRuntime(): RuntimeInfo | null {
    return this.runtime;
  }

  readRuntimeFile(): RuntimeInfo | null {
    try {
      if (!fs.existsSync(this.runtimeFile)) return null;
      const raw = JSON.parse(fs.readFileSync(this.runtimeFile, "utf8")) as Partial<RuntimeInfo>;
      if (
        typeof raw.addr !== "string" ||
        !raw.addr.startsWith("127.0.0.1:") ||
        typeof raw.authToken !== "string" ||
        !raw.authToken
      ) {
        return null;
      }
      return {
        pid: typeof raw.pid === "number" ? raw.pid : 0,
        hostKind: raw.hostKind === "cheesedesk" ? "cheesedesk" : "cheeseagentd",
        addr: raw.addr,
        authToken: raw.authToken,
        startedAt: typeof raw.startedAt === "number" ? raw.startedAt : 0,
        heartbeatAt: typeof raw.heartbeatAt === "number" ? raw.heartbeatAt : 0,
      };
    } catch {
      return null;
    }
  }

  async checkHealth(info: RuntimeInfo): Promise<boolean> {
    try {
      const resp = await this.fetchFn(`http://${info.addr}/v1/health`, {
        method: "GET",
        headers: { Authorization: `Bearer ${info.authToken}` },
      });
      return resp.ok;
    } catch {
      return false;
    }
  }

  /** 确保本机存在可用的 ACP 守护进程并建立 WS 事件订阅。 */
  async ensureConnected(allowSpawn = true): Promise<RuntimeInfo | null> {
    if (this.disposed) return null;
    if (this.runtime && (await this.checkHealth(this.runtime))) {
      this.connectWebSocket(this.runtime);
      return this.runtime;
    }

    const fromDisk = this.readRuntimeFile();
    if (fromDisk && (await this.checkHealth(fromDisk))) {
      this.runtime = fromDisk;
      this.connectWebSocket(fromDisk);
      return fromDisk;
    }

    if (!allowSpawn) {
      return null;
    }

    await this.spawnFallbackDaemon();
    for (let i = 0; i < 15; i += 1) {
      await new Promise((r) => setTimeout(r, 200));
      const next = this.readRuntimeFile();
      if (next && (await this.checkHealth(next))) {
        this.runtime = next;
        this.connectWebSocket(next);
        return next;
      }
    }
    return null;
  }

  private async spawnFallbackDaemon(): Promise<void> {
    if (this.spawned && this.spawned.exitCode === null) {
      return;
    }
    const candidates: Array<{ cmd: string; args: string[]; cwd?: string }> = [];
    if (this.daemonBinaryPath && fs.existsSync(this.daemonBinaryPath)) {
      candidates.push({ cmd: this.daemonBinaryPath, args: ["--host-kind=cheeseagentd"] });
    }
    const wsRoot = vscode.workspace.workspaceFolders?.[0]?.uri.fsPath;
    if (wsRoot) {
      const agentCoreDir = path.join(wsRoot, "apps", "shared", "agent-core");
      if (fs.existsSync(path.join(agentCoreDir, "cmd", "cheeseagentd", "main.go"))) {
        candidates.push({
          cmd: "go",
          args: ["run", "./cmd/cheeseagentd", "--host-kind=cheeseagentd"],
          cwd: agentCoreDir,
        });
      }
    }
    candidates.push({ cmd: "cheeseagentd", args: ["--host-kind=cheeseagentd"] });

    for (const c of candidates) {
      try {
        this.logger?.(`[agent-daemon] spawning ${c.cmd} ${c.args.join(" ")}`);
        const child = spawn(c.cmd, c.args, {
          cwd: c.cwd,
          stdio: "ignore",
          detached: false,
        });
        this.spawned = child;
        child.on("exit", () => {
          if (this.spawned === child) this.spawned = null;
        });
        child.on("error", () => {
          if (this.spawned === child) this.spawned = null;
        });
        return;
      } catch {
        // try next candidate
      }
    }
  }

  private connectWebSocket(info: RuntimeInfo): void {
    if (this.disposed) return;
    if (this.ws && (this.ws.readyState === WebSocket.OPEN || this.ws.readyState === WebSocket.CONNECTING)) {
      return;
    }
    if (typeof globalThis.WebSocket !== "function") {
      return;
    }
    const wsUrl = `ws://${info.addr}/v1/events?token=${encodeURIComponent(info.authToken)}`;
    const socket = new globalThis.WebSocket(wsUrl);
    this.ws = socket;

    socket.onmessage = (ev) => {
      try {
        const parsed = JSON.parse(String(ev.data)) as AgentDaemonEvent;
        if (!parsed || typeof parsed.type !== "string") return;
        this.emit(parsed);
        if (parsed.type === "runtime_yielding") {
          this.runtime = null;
          socket.close();
          this.scheduleReconnect(1200);
        }
      } catch {
        // ignore malformed event frames
      }
    };

    socket.onclose = () => {
      if (this.ws === socket) this.ws = null;
      if (!this.disposed) {
        this.scheduleReconnect(2500);
      }
    };

    socket.onerror = () => {
      try {
        socket.close();
      } catch {
        // ignore
      }
    };
  }

  private scheduleReconnect(delayMs: number): void {
    if (this.disposed || this.reconnectTimer) return;
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null;
      void this.ensureConnected(true);
    }, delayMs);
  }

  private async requestJson<T>(
    method: string,
    pathname: string,
    body?: unknown,
  ): Promise<T> {
    const info = await this.ensureConnected(true);
    if (!info) {
      throw new Error("本机 ACP 守护进程未运行或无法启动");
    }
    const resp = await this.fetchFn(`http://${info.addr}${pathname}`, {
      method,
      headers: {
        Authorization: `Bearer ${info.authToken}`,
        ...(body !== undefined ? { "Content-Type": "application/json" } : {}),
      },
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    if (!resp.ok) {
      const txt = await resp.text().catch(() => "");
      throw new Error(txt || `HTTP ${resp.status}`);
    }
    return (await resp.json()) as T;
  }

  detectEngines(): Promise<AcpEngineInfo[]> {
    return this.requestJson<AcpEngineInfo[]>("GET", "/v1/agents/detect");
  }

  deleteProfile(botUserId: string): Promise<void> {
    return this.requestJson<void>("DELETE", `/v1/profiles/${encodeURIComponent(botUserId.trim())}`);
  }

  listThreads(): Promise<AgentThreadRecord[]> {
    return this.requestJson<AgentThreadRecord[]>("GET", "/v1/threads");
  }

  createThread(payload: Partial<AgentThreadRecord> & { conversationId: string; title: string; repoRoot: string; activeAgentId: string; permissionMode: AgentPermissionMode; useWorktree?: boolean }): Promise<AgentThreadRecord> {
    return this.requestJson<AgentThreadRecord>("POST", "/v1/threads", payload);
  }

  updateThread(
    conversationId: string,
    patch: Partial<Pick<AgentThreadRecord, "activeAgentId" | "permissionMode" | "worktreePath" | "useWorktree" | "title">>,
  ): Promise<AgentThreadRecord> {
    return this.requestJson<AgentThreadRecord>(
      "PATCH",
      `/v1/threads/${encodeURIComponent(conversationId)}`,
      patch,
    );
  }

  resetThread(conversationId: string): Promise<void> {
    return this.requestJson<void>(
      "POST",
      `/v1/threads/${encodeURIComponent(conversationId)}/reset`,
      {},
    );
  }

  startTurn(
    conversationId: string,
    payload: { prompt: string; quotedText?: string; senderId: string; isOwner: boolean },
  ): Promise<{ taskId: string }> {
    return this.requestJson<{ taskId: string }>(
      "POST",
      `/v1/threads/${encodeURIComponent(conversationId)}/turns`,
      payload,
    );
  }

  cancelTurn(taskId: string): Promise<void> {
    return this.requestJson<void>(
      "POST",
      `/v1/turns/${encodeURIComponent(taskId)}/cancel`,
      {},
    );
  }

  resolvePermission(
    nonce: string,
    decision: "once" | "session" | "deny",
    actorUserId: string,
  ): Promise<void> {
    return this.requestJson<void>(
      "POST",
      `/v1/permissions/${encodeURIComponent(nonce)}`,
      { decision, actorUserId },
    );
  }

  getThreadDiff(conversationId: string): Promise<{
    baseRev: string;
    files: Array<{ path: string; additions: number; deletions: number }>;
    patch: string;
  }> {
    return this.requestJson(
      "GET",
      `/v1/threads/${encodeURIComponent(conversationId)}/diff`,
    );
  }

  commitThreadWorktree(conversationId: string, message: string): Promise<void> {
    return this.requestJson<void>(
      "POST",
      `/v1/threads/${encodeURIComponent(conversationId)}/commit`,
      { message },
    );
  }

  mergeThreadWorktree(conversationId: string): Promise<void> {
    return this.requestJson<void>(
      "POST",
      `/v1/threads/${encodeURIComponent(conversationId)}/merge`,
      {},
    );
  }

  cleanupThreadWorktree(conversationId: string, force: boolean): Promise<void> {
    return this.requestJson<void>(
      "POST",
      `/v1/threads/${encodeURIComponent(conversationId)}/cleanup`,
      { force },
    );
  }

  dispose(): void {
    this.disposed = true;
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    if (this.ws) {
      try {
        this.ws.close();
      } catch {
        // ignore
      }
      this.ws = null;
    }
    this.eventListeners.clear();
  }
}
