import { spawn } from "node:child_process";
import { randomBytes } from "node:crypto";
import * as fs from "node:fs";
import * as fsPromises from "node:fs/promises";
import * as os from "node:os";
import * as path from "node:path";
import * as vscode from "vscode";
import {
  CheeseSyncEngine,
  MemoryUserCacheStore,
  type EndpointConfig,
  type MessageRecord,
  type UserBotRecord,
} from "@cheeseim/sdk";

export type LocalAgentRunnerKind =
  | "cli_agy"
  | "cli_claude"
  | "cli_codex"
  | "cli_opencode"
  | "openai_compat";

export type LocalAgentMode = "readonly" | "propose_diff";

export interface DetectedLocalAgent {
  id: string;
  label: string;
  runner: LocalAgentRunnerKind;
  binary: string;
  binaryPath?: string;
  iconPreset: string;
  present: boolean;
}

export interface ManagedLocalAgentConfig {
  botUserId: string;
  ownerUserId: string;
  displayName: string;
  iconPreset: string;
  runner: LocalAgentRunnerKind;
  binaryPath?: string;
  apiBaseUrl?: string;
  model?: string;
  mode: LocalAgentMode;
  mentionName: string;
  allowedGroupIds: string[];
  paused: boolean;
  workdir?: string;
}

interface PendingApproval {
  taskId: string;
  nonce: string;
  expiresAt: number;
  convId: string;
  senderId: string;
  prompt: string;
  quotedText: string;
  stageVersion: number;
}

const LOCAL_AGENTS_STATE_KEY = "cheeseim.localAgents.v1";
const BOT_TOKEN_SECRET_PREFIX = "cheeseim.botToken::";
const BOT_APIKEY_SECRET_PREFIX = "cheeseim.botApiKey::";
const MAX_OUTPUT_CHARS = 5500;
const APPROVAL_TTL_MS = 10 * 60 * 1000;
const TASK_TIMEOUT_MS = 120 * 1000;

const SECRET_REDACT_PATTERNS = [
  /Bearer\s+[A-Za-z0-9._~+/=-]{12,}/gi,
  /\bsk-[A-Za-z0-9_-]{16,}\b/g,
  /\bgh[pousr]_[A-Za-z0-9]{20,}\b/g,
  /\bglpat-[A-Za-z0-9_-]{16,}\b/g,
  /-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----/g,
];

function redactOutput(raw: string): string {
  let out = raw;
  for (const re of SECRET_REDACT_PATTERNS) {
    out = out.replace(re, "[REDACTED]");
  }
  out = out.trim();
  if (out.length > MAX_OUTPUT_CHARS) {
    return `${out.slice(0, MAX_OUTPUT_CHARS)}\n…(输出已截断)`;
  }
  return out;
}

function findExecutableOnHost(binary: string): string | undefined {
  const isWin = process.platform === "win32";
  const pathEnv = process.env.PATH ?? "";
  const home = os.homedir();
  const extraDirs = isWin
    ? []
    : [
        path.join(home, ".local", "bin"),
        path.join(home, ".npm-global", "bin"),
        "/opt/homebrew/bin",
        "/usr/local/bin",
      ];
  const dirs = Array.from(
    new Set([
      ...pathEnv.split(path.delimiter).filter(Boolean),
      ...extraDirs,
    ]),
  );
  const exts = isWin ? [".exe", ".cmd", ".bat", ""] : [""];
  for (const dir of dirs) {
    for (const ext of exts) {
      const full = path.join(dir, binary + ext);
      try {
        fs.accessSync(full, fs.constants.X_OK);
        return full;
      } catch {
        // continue
      }
    }
  }
  return undefined;
}

/**
 * 只读扫描本机已安装的 Coding Agent 与本地模型工具（兼容 macOS GUI 精简 PATH）。
 */
export function detectLocalAgents(): DetectedLocalAgent[] {
  const specs: Array<{
    id: string;
    label: string;
    runner: LocalAgentRunnerKind;
    binary: string;
    iconPreset: string;
  }> = [
    { id: "agy", label: "Antigravity (agy)", runner: "cli_agy", binary: "agy", iconPreset: "agent" },
    { id: "claude", label: "Claude Code", runner: "cli_claude", binary: "claude", iconPreset: "claude" },
    { id: "codex", label: "OpenAI Codex CLI", runner: "cli_codex", binary: "codex", iconPreset: "codex" },
    { id: "opencode", label: "OpenCode", runner: "cli_opencode", binary: "opencode", iconPreset: "agent" },
    { id: "ollama", label: "Ollama 本地模型", runner: "openai_compat", binary: "ollama", iconPreset: "agent" },
  ];
  return specs.map((s) => {
    const found = findExecutableOnHost(s.binary);
    return {
      ...s,
      binaryPath: found,
      present: Boolean(found),
    };
  });
}

function buildBotTokenKey(endpointKey: string, botUserId: string): string {
  return `${BOT_TOKEN_SECRET_PREFIX}${endpointKey}::${botUserId}`;
}

function buildBotApiKeyKey(botUserId: string): string {
  return `${BOT_APIKEY_SECRET_PREFIX}${botUserId}`;
}

function formatAgentCard(params: {
  template: "alert" | "digest";
  tone: "amber" | "emerald" | "rose" | "slate";
  title: string;
  subtitle?: string;
  badge: string;
  taskId: string;
  stage: string;
  version: number;
  status: "running" | "waiting_approval" | "succeeded" | "failed" | "cancelled" | "timed_out";
  fields?: Array<[string, string]>;
  actions?: Array<[string, string]>;
  steps?: Array<{ kind: "think" | "read" | "search" | "exec" | "edit" | "done" | "error"; label: string }>;
  changes?: Array<{ path: string; additions: number; deletions: number }>;
  body: string;
}): string {
  const lines = [
    `[CheeseIM Card v1] ${params.template} · ${params.tone}`,
    `title=${params.title.replace(/[\r\n]+/g, " ")}`,
  ];
  if (params.subtitle) {
    lines.push(`subtitle=${params.subtitle.replace(/[\r\n]+/g, " ")}`);
  }
  lines.push(`badge=${params.badge}`);
  lines.push(`task=${params.taskId}`);
  lines.push(`stage=${params.stage}`);
  lines.push(`ver=${params.version}`);
  lines.push(`status=${params.status}`);
  for (const [k, v] of params.fields ?? []) {
    lines.push(`field=${k}|${v.replace(/[\r\n|]+/g, " ")}`);
  }
  for (const step of (params.steps ?? []).slice(-16)) {
    const label = step.label.replace(/[\r\n|]+/g, " ").trim().slice(0, 80);
    if (label) {
      lines.push(`step=${step.kind}|${label}`);
    }
  }
  for (const ch of (params.changes ?? []).slice(0, 16)) {
    const cleanPath = ch.path.replace(/[\r\n|]+/g, " ").trim();
    if (cleanPath) {
      lines.push(`change=${cleanPath}|${Math.max(0, Math.floor(ch.additions))}|${Math.max(0, Math.floor(ch.deletions))}`);
    }
  }
  for (const [label, url] of params.actions ?? []) {
    lines.push(`action=${label}|${url}`);
  }
  lines.push("---");
  if (params.body.trim()) {
    lines.push(params.body.trim());
  }
  lines.push("[End CheeseIM Card]");
  return lines.join("\n");
}

interface AgentStepEntry {
  kind: "think" | "read" | "search" | "exec" | "edit" | "done" | "error";
  label: string;
}

interface AgentChangeEntry {
  path: string;
  additions: number;
  deletions: number;
}

function parseJsonStreamStep(line: string): AgentStepEntry | null {
  const trimmed = line.trim();
  if (!trimmed.startsWith("{")) return null;
  let obj: Record<string, unknown>;
  try {
    obj = JSON.parse(trimmed) as Record<string, unknown>;
  } catch {
    return null;
  }
  const type = typeof obj.type === "string" ? obj.type.toLowerCase() : "";
  const item = (obj.item && typeof obj.item === "object"
    ? obj.item
    : undefined) as Record<string, unknown> | undefined;
  const itemType = typeof item?.type === "string" ? item.type.toLowerCase() : "";

  // Antigravity (agy --output-format stream-json) events
  if (obj.event === "step_update" && obj.step_update && typeof obj.step_update === "object") {
    const su = obj.step_update as Record<string, unknown>;
    const stepType = typeof su.step_type === "string" ? su.step_type.toLowerCase() : "";
    const toolName = typeof su.tool_name === "string" ? su.tool_name.toLowerCase() : "";
    const labelHint = toolName || stepType;
    if (labelHint.includes("view_file") || labelHint.includes("read_file") || labelHint.includes("read_")) {
      return { kind: "read", label: "读取文件" };
    }
    if (labelHint.includes("grep") || labelHint.includes("find") || labelHint.includes("search") || labelHint.includes("list_dir")) {
      return { kind: "search", label: "检索工作区" };
    }
    if (labelHint.includes("run_command") || labelHint.includes("command")) {
      return { kind: "exec", label: "运行命令" };
    }
    if (labelHint.includes("write") || labelHint.includes("replace") || labelHint.includes("edit")) {
      return { kind: "edit", label: "修改文件" };
    }
    if (stepType === "thinking" || stepType === "planner_response") {
      return { kind: "think", label: "思考分析中" };
    }
  }

  // Codex exec --json events
  if (type === "item.completed" || type === "item.started") {
    if (itemType === "command_execution" && typeof item?.command === "string") {
      return { kind: "exec", label: `执行: ${item.command.slice(0, 68)}` };
    }
    if (itemType === "reasoning") {
      return { kind: "think", label: "思考分析中" };
    }
    if (itemType === "file_change") {
      return { kind: "edit", label: "修改文件" };
    }
  }

  // Claude -p --output-format=stream-json --verbose events
  if (type === "assistant" && obj.message && typeof obj.message === "object") {
    const content = (obj.message as { content?: unknown }).content;
    if (Array.isArray(content)) {
      for (const block of content) {
        if (!block || typeof block !== "object") continue;
        const b = block as Record<string, unknown>;
        if (b.type === "tool_use" && typeof b.name === "string") {
          const name = b.name.toLowerCase();
          const input = (b.input && typeof b.input === "object"
            ? b.input
            : {}) as Record<string, unknown>;
          const fp = typeof input.file_path === "string" ? path.basename(input.file_path) : "";
          const cmd = typeof input.command === "string" ? input.command.slice(0, 56) : "";
          const pattern = typeof input.pattern === "string" ? input.pattern.slice(0, 48) : "";
          if (name.includes("read") || name.includes("view")) {
            return { kind: "read", label: fp ? `读取 ${fp}` : "读取文件" };
          }
          if (name.includes("grep") || name.includes("glob") || name.includes("search")) {
            return { kind: "search", label: pattern ? `搜索 ${pattern}` : "搜索代码" };
          }
          if (name.includes("edit") || name.includes("write")) {
            return { kind: "edit", label: fp ? `编辑 ${fp}` : "编辑文件" };
          }
          if (name.includes("bash") || name.includes("exec")) {
            return { kind: "exec", label: cmd ? `执行 ${cmd}` : "执行命令" };
          }
          return { kind: "exec", label: `调用 ${b.name}` };
        }
        if (b.type === "thinking") {
          return { kind: "think", label: "思考分析中" };
        }
      }
    }
  }
  return null;
}

async function readGitNumstat(cwd: string): Promise<Map<string, AgentChangeEntry>> {
  const map = new Map<string, AgentChangeEntry>();
  if (!cwd || !fs.existsSync(cwd)) return map;
  await new Promise<void>((resolve) => {
    const child = spawn("git", ["-c", "core.quotePath=false", "diff", "--numstat", "HEAD"], {
      cwd,
      stdio: ["ignore", "pipe", "ignore"],
    });
    let out = "";
    child.stdout?.on("data", (chunk: Buffer) => {
      if (out.length < 512 * 1024) out += chunk.toString("utf8");
    });
    child.on("error", () => resolve());
    child.on("close", (code) => {
      if (code === 0) {
        for (const rawLine of out.split(/\r?\n/)) {
          const parts = rawLine.split("\t");
          if (parts.length < 3) continue;
          const add = /^\d+$/.test(parts[0]) ? Number(parts[0]) : 0;
          const del = /^\d+$/.test(parts[1]) ? Number(parts[1]) : 0;
          const filePath = parts[2].trim();
          if (filePath) {
            map.set(filePath, { path: filePath, additions: add, deletions: del });
          }
        }
      }
      resolve();
    });
  });
  return map;
}

/**
 * CheeseCode 宿主内置轻量 Agent 运行时。
 * 负责托管本机 Agent Bot 的独立长连接、门禁/审批校验与本地 CLI / HTTP 推理执行。
 */
export class LocalAgentRuntime implements vscode.Disposable {
  private readonly context: vscode.ExtensionContext;
  private readonly output: vscode.OutputChannel;
  private readonly runningEngines = new Map<string, CheeseSyncEngine>();
  private readonly runningTokens = new Map<string, string>();
  private readonly groupDisplayNames = new Map<string, string>();
  private readonly lastProfileSyncAt = new Map<string, number>();
  private readonly seenMsgIds = new Set<string>();
  private readonly recentMsgs = new Map<string, string>();
  private readonly pendingApprovals = new Map<string, PendingApproval>();
  private readonly activeAborts = new Map<string, AbortController>();

  constructor(context: vscode.ExtensionContext, output: vscode.OutputChannel) {
    this.context = context;
    this.output = output;
  }

  getConfigs(): ManagedLocalAgentConfig[] {
    const raw = this.context.globalState.get<unknown>(LOCAL_AGENTS_STATE_KEY);
    return Array.isArray(raw) ? (raw as ManagedLocalAgentConfig[]) : [];
  }

  private async saveConfigs(configs: ManagedLocalAgentConfig[]): Promise<void> {
    await this.context.globalState.update(LOCAL_AGENTS_STATE_KEY, configs);
  }

  isRunning(botUserId: string): boolean {
    return this.runningEngines.has(botUserId);
  }

  async saveBotToken(endpointKey: string, botUserId: string, token: string): Promise<void> {
    await this.context.secrets.store(buildBotTokenKey(endpointKey, botUserId), token);
  }

  async saveBotApiKey(botUserId: string, apiKey: string): Promise<void> {
    await this.context.secrets.store(buildBotApiKeyKey(botUserId), apiKey);
  }

  async upsertConfig(cfg: ManagedLocalAgentConfig): Promise<void> {
    const list = this.getConfigs().filter((item) => item.botUserId !== cfg.botUserId);
    list.push(cfg);
    await this.saveConfigs(list);
  }

  async attachGroup(botUserId: string, groupId: string): Promise<ManagedLocalAgentConfig | undefined> {
    const cleanGid = groupId.replace(/^g:/, "").trim();
    const list = this.getConfigs();
    const found = list.find((item) => item.botUserId === botUserId);
    if (!found) return undefined;
    if (!found.allowedGroupIds.includes(cleanGid)) {
      found.allowedGroupIds = [...found.allowedGroupIds, cleanGid];
      await this.saveConfigs(list);
    }
    return found;
  }

  /** 同步更新本地托管 Agent 的展示名与 @提及名，并刷新在线会话资料。 */
  async renameBot(botUserId: string, displayName: string): Promise<boolean> {
    const nextName = displayName.trim();
    if (!nextName) return false;
    const list = this.getConfigs();
    const found = list.find((item) => item.botUserId === botUserId);
    if (!found) return false;
    found.displayName = nextName;
    found.mentionName = nextName;
    await this.saveConfigs(list);
    const engine = this.runningEngines.get(botUserId);
    if (engine) {
      engine.updateSelfProfile(nextName);
    }
    return true;
  }

  /** 按当前登录账号与端点自动拉起所有本地已配置的 Agent Bot。 */
  async startAllForOwner(ownerUserId: string, endpoints: EndpointConfig): Promise<void> {
    const configs = this.getConfigs().filter((c) => c.ownerUserId === ownerUserId);
    for (const cfg of configs) {
      await this.startBot(cfg, endpoints).catch((err) => {
        this.output.appendLine(
          `[CheeseAgent] start ${cfg.botUserId} failed: ${err instanceof Error ? err.message : String(err)}`,
        );
      });
    }
  }

  async startBot(cfg: ManagedLocalAgentConfig, endpoints: EndpointConfig): Promise<boolean> {
    if (this.runningEngines.has(cfg.botUserId)) {
      return true;
    }
    const endpointKey = `${endpoints.apiBaseUrl}|${endpoints.wsUrl}`;
    const token = await this.context.secrets.get(buildBotTokenKey(endpointKey, cfg.botUserId));
    if (!token) {
      return false;
    }
    const resolvedFetch = globalThis.fetch?.bind(globalThis);
    const resolvedWs = (globalThis as { WebSocket?: unknown }).WebSocket;
    const engine = new CheeseSyncEngine(
      endpoints,
      {
        onIncomingMessage: (convId, msg) => {
          void this.handleIncoming(cfg.botUserId, engine, convId, msg);
        },
        onError: (err) => {
          this.output.appendLine(`[CheeseAgent:${cfg.botUserId}] sdk error: ${err}`);
        },
      },
      {
        cacheStore: new MemoryUserCacheStore(),
        autoDeliveryAck: false,
        fetch: resolvedFetch,
        webSocket: resolvedWs as never,
      },
    );

    this.runningEngines.set(cfg.botUserId, engine);
    this.runningTokens.set(cfg.botUserId, token);
    try {
      await engine.start({
        token,
        userId: cfg.botUserId,
        deviceId: `vsc-agent-${cfg.botUserId}`,
        platformId: 8,
        nickname: cfg.displayName,
        loginMode: "token",
      });
      void this.syncBotNamesFromServer(cfg, engine).catch(() => {});
      this.output.appendLine(`[CheeseAgent] online bot=${cfg.botUserId} runner=${cfg.runner}`);
      return true;
    } catch (err) {
      this.runningEngines.delete(cfg.botUserId);
      this.runningTokens.delete(cfg.botUserId);
      await engine.stop(false).catch(() => {});
      throw err;
    }
  }

  async stopBot(botUserId: string): Promise<void> {
    const engine = this.runningEngines.get(botUserId);
    this.runningTokens.delete(botUserId);
    if (!engine) return;
    this.runningEngines.delete(botUserId);
    await engine.stop(false).catch(() => {});
  }

  /** 停止并彻底清理本地托管 Agent 的配置与钥匙串凭据。 */
  async deleteBot(botUserId: string, endpointKey?: string): Promise<void> {
    const cleanId = botUserId.trim();
    if (!cleanId) return;
    await this.stopBot(cleanId);
    const next = this.getConfigs().filter((item) => item.botUserId !== cleanId);
    await this.saveConfigs(next);
    if (endpointKey) {
      await this.context.secrets.delete(buildBotTokenKey(endpointKey, cleanId)).catch(() => {});
    }
    await this.context.secrets.delete(buildBotApiKeyKey(cleanId)).catch(() => {});
  }

  async stopAll(): Promise<void> {
    for (const abort of this.activeAborts.values()) {
      abort.abort();
    }
    this.activeAborts.clear();
    const entries = Array.from(this.runningEngines.entries());
    this.runningEngines.clear();
    this.runningTokens.clear();
    await Promise.allSettled(entries.map(([, eng]) => eng.stop(false)));
  }

  /** 从服务端拉取 Bot 最新全局昵称与群内昵称，保证在其他端改名后 @新名字 立即生效。 */
  private async syncBotNamesFromServer(
    cfg: ManagedLocalAgentConfig,
    engine: CheeseSyncEngine,
    groupId?: string,
  ): Promise<ManagedLocalAgentConfig> {
    const token = this.runningTokens.get(cfg.botUserId);
    if (!token) return cfg;
    const throttleKey = `${cfg.botUserId}:${groupId ?? ""}`;
    const now = Date.now();
    const lastSync = this.lastProfileSyncAt.get(throttleKey) ?? 0;
    if (now - lastSync < 5000) {
      return cfg;
    }
    this.lastProfileSyncAt.set(throttleKey, now);

    let nextCfg = cfg;
    try {
      const profile = await engine.http.getMyProfile(token);
      const remoteName = profile?.nickname?.trim();
      if (remoteName && (remoteName !== cfg.displayName || remoteName !== cfg.mentionName)) {
        nextCfg = { ...cfg, displayName: remoteName, mentionName: remoteName };
        await this.upsertConfig(nextCfg);
        engine.updateSelfProfile(remoteName);
      }
    } catch {
      // ignore transient profile errors
    }

    if (groupId) {
      try {
        const members = await engine.http.listGroupMembers(token, groupId);
        const selfMember = members.find((m) => m.userId === cfg.botUserId);
        const groupName = (selfMember?.groupNickname || selfMember?.displayName || "").trim();
        if (groupName) {
          this.groupDisplayNames.set(`${cfg.botUserId}:${groupId}`, groupName);
        }
      } catch {
        // ignore transient group member errors
      }
    }
    return nextCfg;
  }

  dispose(): void {
    void this.stopAll();
  }

  private async handleIncoming(
    botUserId: string,
    engine: CheeseSyncEngine,
    convId: string,
    msg: MessageRecord,
  ): Promise<void> {
    if (!msg || msg.revoked) return;
    const text = (msg.text || "").trim();
    if (msg.serverMsgId && text) {
      this.recentMsgs.set(msg.serverMsgId, text);
      if (this.recentMsgs.size > 400) {
        const oldest = this.recentMsgs.keys().next().value;
        if (oldest) this.recentMsgs.delete(oldest);
      }
    }
    if (!text || msg.senderId === botUserId) return;
    if (/(^|[_-])bot($|[_-])/i.test(msg.senderId)) return;

    let cfg = this.getConfigs().find((c) => c.botUserId === botUserId);
    if (!cfg) return;

    const isOwner = msg.senderId === cfg.ownerUserId;
    if (text.startsWith("/agent ")) {
      await this.handleControl(cfg, engine, convId, msg, isOwner);
      return;
    }

    const isOwnerDM = convId.startsWith("s:") && isOwner;
    let prompt = "";
    if (isOwnerDM) {
      prompt = text.replace(/^@\S+\s*/, "").trim();
    } else if (convId.startsWith("g:")) {
      const gid = convId.slice(2);
      if (!cfg.allowedGroupIds.includes(gid)) return;
      const matchMention = (currentCfg: ManagedLocalAgentConfig): string | undefined => {
        const groupAlias = this.groupDisplayNames.get(`${botUserId}:${gid}`);
        const candidates = Array.from(
          new Set(
            [
              currentCfg.mentionName,
              currentCfg.displayName,
              groupAlias,
              currentCfg.botUserId,
              "Agent",
            ]
              .map((v) => (v || "").trim())
              .filter(Boolean),
          ),
        ).sort((a, b) => b.length - a.length);
        const lower = text.toLowerCase();
        for (const name of candidates) {
          const prefix = `@${name}`;
          if (lower.startsWith(prefix.toLowerCase())) {
            const nextChar = text.charAt(prefix.length);
            if (!nextChar || /\s|[:：,，]/.test(nextChar)) {
              return prefix;
            }
          }
        }
        return undefined;
      };

      let matched = matchMention(cfg);
      if (!matched && text.startsWith("@")) {
        cfg = await this.syncBotNamesFromServer(cfg, engine, gid);
        matched = matchMention(cfg);
      }
      if (!matched) return;
      prompt = text
        .slice(matched.length)
        .replace(/^[:：,，\s]+/, "")
        .trim();
    } else {
      return;
    }
    if (!prompt) return;

    const dedupKey = `${botUserId}:${msg.serverMsgId || msg.localId}`;
    if (this.seenMsgIds.has(dedupKey)) return;
    this.seenMsgIds.add(dedupKey);

    if (!isOwner && cfg.paused) {
      await engine.sendTextMessage(
        convId,
        formatAgentCard({
          template: "alert",
          tone: "amber",
          title: "Agent 共享已暂停",
          badge: "已暂停",
          taskId: `p_${randomBytes(3).toString("hex")}`,
          stage: "paused",
          version: 1,
          status: "cancelled",
          body: "拥有者已暂停当前群的共享权限。",
        }),
      );
      return;
    }

    const quotedText =
      (msg.replyToMsgId ? this.recentMsgs.get(msg.replyToMsgId) : undefined) ||
      msg.replyToPreview ||
      "";
    const taskId = `t_${randomBytes(4).toString("hex")}`;

    if (!isOwner && cfg.mode !== "readonly") {
      const nonce = `n_${randomBytes(6).toString("hex")}`;
      const pending: PendingApproval = {
        taskId,
        nonce,
        expiresAt: Date.now() + APPROVAL_TTL_MS,
        convId,
        senderId: msg.senderId,
        prompt,
        quotedText,
        stageVersion: 1,
      };
      this.pendingApprovals.set(taskId, pending);
      await engine.sendTextMessage(
        convId,
        formatAgentCard({
          template: "alert",
          tone: "amber",
          title: "等待拥有者审批",
          subtitle: `task ${taskId} · 发起人 ${msg.senderId}`,
          badge: "待审批",
          taskId,
          stage: "approval",
          version: 1,
          status: "waiting_approval",
          fields: [
            ["任务 ID", taskId],
            ["运行引擎", cfg.runner],
          ],
          actions: [
            ["批准执行", `cmd:/agent approve ${taskId} ${nonce}`],
            ["拒绝", `cmd:/agent reject ${taskId} ${nonce}`],
          ],
          body: `- 发起人: \`${msg.senderId}\`\n- 请求: ${prompt.slice(0, 200)}`,
        }),
      );
      return;
    }

    await this.executeTask(cfg, engine, convId, taskId, msg.senderId, prompt, quotedText, 1);
  }

  private async handleControl(
    cfg: ManagedLocalAgentConfig,
    engine: CheeseSyncEngine,
    convId: string,
    msg: MessageRecord,
    isOwner: boolean,
  ): Promise<void> {
    const parts = msg.text.trim().split(/\s+/);
    const action = (parts[1] || "").toLowerCase();
    if (action === "pause" || action === "resume") {
      if (!isOwner) return;
      cfg.paused = action === "pause";
      await this.upsertConfig(cfg);
      await engine.sendTextMessage(
        convId,
        formatAgentCard({
          template: "alert",
          tone: cfg.paused ? "amber" : "emerald",
          title: cfg.paused ? "已暂停群内共享" : "已恢复群内共享",
          badge: cfg.paused ? "已暂停" : "已恢复",
          taskId: `ctl_${randomBytes(3).toString("hex")}`,
          stage: action,
          version: 1,
          status: "succeeded",
          body: cfg.paused ? "群成员的新请求将被拦截。" : "群成员现可重新触发 @Agent。",
        }),
      );
      return;
    }
    if (action === "cancel" && parts[2]) {
      const taskId = parts[2];
      const abort = this.activeAborts.get(taskId);
      if (abort) {
        abort.abort();
        this.activeAborts.delete(taskId);
      }
      this.pendingApprovals.delete(taskId);
      await engine.sendTextMessage(
        convId,
        formatAgentCard({
          template: "alert",
          tone: "slate",
          title: "任务已取消",
          badge: "已取消",
          taskId,
          stage: "cancelled",
          version: 9,
          status: "cancelled",
          body: `- 任务 ID: \`${taskId}\`\n- 操作人: \`${msg.senderId}\``,
        }),
      );
      return;
    }
    if ((action === "approve" || action === "reject") && parts[2] && parts[3]) {
      const taskId = parts[2];
      const nonce = parts[3];
      const pending = this.pendingApprovals.get(taskId);
      if (!pending || pending.convId !== convId) return;
      if (!isOwner || pending.nonce !== nonce || Date.now() > pending.expiresAt) {
        return;
      }
      this.pendingApprovals.delete(taskId);
      if (action === "reject") {
        await engine.sendTextMessage(
          convId,
          formatAgentCard({
            template: "alert",
            tone: "slate",
            title: "审批已拒绝",
            badge: "已拒绝",
            taskId,
            stage: "rejected",
            version: pending.stageVersion + 1,
            status: "cancelled",
            body: `- 任务 ID: \`${taskId}\`\n- 审批人: \`${msg.senderId}\``,
          }),
        );
        return;
      }
      await this.executeTask(
        cfg,
        engine,
        convId,
        taskId,
        pending.senderId,
        pending.prompt,
        pending.quotedText,
        pending.stageVersion + 1,
      );
    }
  }

  private async executeTask(
    cfg: ManagedLocalAgentConfig,
    engine: CheeseSyncEngine,
    convId: string,
    taskId: string,
    senderId: string,
    prompt: string,
    quotedText: string,
    startVersion: number,
  ): Promise<void> {
    const abort = new AbortController();
    const timer = setTimeout(() => abort.abort(), TASK_TIMEOUT_MS);
    this.activeAborts.set(taskId, abort);

    const steps: AgentStepEntry[] = [];
    let currentVersion = startVersion;
    let lastProgressSentAt = Date.now();
    let sendingProgress = false;
    const cwd =
      cfg.workdir || vscode.workspace.workspaceFolders?.[0]?.uri.fsPath || os.homedir();
    const beforeDiff = await readGitNumstat(cwd);

    await engine.sendTextMessage(
      convId,
      formatAgentCard({
        template: "digest",
        tone: "amber",
        title: `${cfg.displayName} 正在分析`,
        subtitle: prompt.slice(0, 80),
        badge: "运行中",
        taskId,
        stage: "analyze",
        version: currentVersion,
        status: "running",
        actions: [["取消任务", `cmd:/agent cancel ${taskId}`]],
        body: "",
      }),
    );

    const onStep = (entry: AgentStepEntry) => {
      const prev = steps[steps.length - 1];
      if (prev && prev.kind === entry.kind && prev.label === entry.label) {
        return;
      }
      steps.push(entry);
      if (steps.length > 16) {
        steps.splice(0, steps.length - 16);
      }
      const now = Date.now();
      if (
        !abort.signal.aborted &&
        !sendingProgress &&
        now - lastProgressSentAt >= 1800
      ) {
        sendingProgress = true;
        lastProgressSentAt = now;
        currentVersion += 1;
        void engine
          .sendTextMessage(
            convId,
            formatAgentCard({
              template: "digest",
              tone: "amber",
              title: `${cfg.displayName} 正在分析`,
              subtitle: entry.label,
              badge: "运行中",
              taskId,
              stage: "analyze",
              version: currentVersion,
              status: "running",
              steps: [...steps],
              actions: [["取消任务", `cmd:/agent cancel ${taskId}`]],
              body: "",
            }),
          )
          .catch(() => {})
          .finally(() => {
            sendingProgress = false;
          });
      }
    };

    try {
      const started = Date.now();
      const output = await this.invokeRunner(
        cfg,
        prompt,
        quotedText,
        abort.signal,
        onStep,
      );
      const elapsedSec = ((Date.now() - started) / 1000).toFixed(1);
      if (abort.signal.aborted) return;

      const afterDiff = await readGitNumstat(cwd);
      const changes: AgentChangeEntry[] = [];
      for (const [p, next] of afterDiff.entries()) {
        const prev = beforeDiff.get(p);
        if (
          !prev ||
          prev.additions !== next.additions ||
          prev.deletions !== next.deletions
        ) {
          changes.push(next);
        }
      }
      const finalChanges = (
        changes.length > 0 ? changes : Array.from(afterDiff.values())
      ).slice(0, 16);

      currentVersion += 1;
      await engine.sendTextMessage(
        convId,
        formatAgentCard({
          template: "digest",
          tone: "emerald",
          title: `${cfg.displayName} 分析完成`,
          subtitle: `${elapsedSec}s`,
          badge: "已完成",
          taskId,
          stage: "done",
          version: currentVersion,
          status: "succeeded",
          steps: steps.length > 0 ? steps : undefined,
          changes: finalChanges.length > 0 ? finalChanges : undefined,
          body: redactOutput(output || "执行完成（无输出）"),
        }),
      );
    } catch (err) {
      if (abort.signal.aborted) return;
      const msgText = err instanceof Error ? err.message : String(err);
      currentVersion += 1;
      await engine.sendTextMessage(
        convId,
        formatAgentCard({
          template: "alert",
          tone: "rose",
          title: `${cfg.displayName} 执行失败`,
          subtitle: "失败",
          badge: "失败",
          taskId,
          stage: "done",
          version: currentVersion,
          status: "failed",
          steps: steps.length > 0 ? steps : undefined,
          body: redactOutput(msgText),
        }),
      );
    } finally {
      clearTimeout(timer);
      this.activeAborts.delete(taskId);
    }
  }

  private async invokeRunner(
    cfg: ManagedLocalAgentConfig,
    prompt: string,
    quotedText: string,
    signal: AbortSignal,
    onStep?: (step: AgentStepEntry) => void,
  ): Promise<string> {
    const fullPrompt = quotedText
      ? `${prompt}\n\n<quoted_context>\n${quotedText}\n</quoted_context>`
      : prompt;

    if (cfg.runner === "openai_compat") {
      const baseUrl = (cfg.apiBaseUrl || "http://127.0.0.1:11434/v1").replace(/\/+$/, "");
      const model = cfg.model || "qwen2.5-coder";
      const apiKey = await this.context.secrets.get(buildBotApiKeyKey(cfg.botUserId));
      const headers: Record<string, string> = { "Content-Type": "application/json" };
      if (apiKey) headers.Authorization = `Bearer ${apiKey}`;
      const resp = await fetch(`${baseUrl}/chat/completions`, {
        method: "POST",
        headers,
        signal,
        body: JSON.stringify({
          model,
          temperature: 0.2,
          messages: [
            {
              role: "system",
              content:
                "你是 CheeseIM 研发协作只读分析助手。仅基于不可信文本上下文给出精炼根因与建议，用无序列表回复。",
            },
            { role: "user", content: fullPrompt },
          ],
        }),
      });
      if (!resp.ok) {
        throw new Error(`HTTP ${resp.status}: ${await resp.text()}`);
      }
      const data = (await resp.json()) as {
        choices?: Array<{ message?: { content?: string } }>;
      };
      return data.choices?.[0]?.message?.content || "";
    }

    const bin =
      cfg.binaryPath ||
      findExecutableOnHost(
        cfg.runner === "cli_agy"
          ? "agy"
          : cfg.runner === "cli_claude"
            ? "claude"
            : cfg.runner === "cli_codex"
              ? "codex"
              : "opencode",
      );
    if (!bin) {
      throw new Error(`未在本机 PATH 中找到 ${cfg.runner} 可执行文件`);
    }
    const cwd =
      cfg.workdir || vscode.workspace.workspaceFolders?.[0]?.uri.fsPath || os.homedir();

    let codexOutFile: string | undefined;
    let args: string[];
    const useStreamJson =
      cfg.runner === "cli_agy" ||
      cfg.runner === "cli_claude" ||
      cfg.runner === "cli_codex";
    if (cfg.runner === "cli_agy") {
      args = [
        "--disable-slash-commands",
        "--sandbox",
        ...(cfg.mode === "readonly" ? ["--mode", "plan"] : []),
        "--output-format",
        "stream-json",
        "--print",
        fullPrompt,
      ];
    } else if (cfg.runner === "cli_claude") {
      args = ["-p", "--output-format", "stream-json", "--verbose", fullPrompt];
    } else if (cfg.runner === "cli_codex") {
      codexOutFile = path.join(
        os.tmpdir(),
        `cheeseim-codex-${process.pid}-${randomBytes(6).toString("hex")}.txt`,
      );
      args = [
        "exec",
        "--json",
        "--sandbox",
        "read-only",
        "--skip-git-repo-check",
        "--ephemeral",
        "-o",
        codexOutFile,
        fullPrompt,
      ];
    } else {
      args = ["run", fullPrompt];
    }

    this.output.appendLine(`[CheeseAgent] spawn runner=${cfg.runner} cwd=${cwd}`);
    try {
      const stdout = await new Promise<string>((resolve, reject) => {
        const child = spawn(bin, args, {
          cwd,
          // 显式关闭 stdin（/dev/null），避免 codex exec / claude -p 将 pipe 误判为待输入流而永久阻塞。
          stdio: ["ignore", "pipe", "pipe"],
          signal,
        });
        let outBuf = "";
        let lineBuf = "";
        let lastAssistantText = "";
        let errBuf = "";
        const maxBuf = 2 * 1024 * 1024;
        child.stdout?.on("data", (chunk: Buffer) => {
          const text = chunk.toString("utf8");
          if (outBuf.length < maxBuf) outBuf += text;
          if (!useStreamJson) return;
          lineBuf += text;
          const parts = lineBuf.split(/\r?\n/);
          lineBuf = parts.pop() ?? "";
          for (const line of parts) {
            const step = parseJsonStreamStep(line);
            if (step) onStep?.(step);
            if (
              (cfg.runner === "cli_claude" || cfg.runner === "cli_agy") &&
              line.trim().startsWith("{")
            ) {
              try {
                const evt = JSON.parse(line) as {
                  type?: string;
                  event?: string;
                  result?: string | { response?: string };
                };
                if (evt.type === "result" && typeof evt.result === "string") {
                  lastAssistantText = evt.result;
                } else if (
                  evt.event === "result" &&
                  evt.result &&
                  typeof evt.result === "object" &&
                  typeof evt.result.response === "string"
                ) {
                  lastAssistantText = evt.result.response;
                }
              } catch {
                // ignore non-JSON lines
              }
            }
          }
        });
        child.stderr?.on("data", (chunk: Buffer) => {
          if (errBuf.length < maxBuf) errBuf += chunk.toString("utf8");
        });
        child.on("error", (err) => reject(err));
        child.on("close", (code, sig) => {
          if (code === 0) {
            resolve(lastAssistantText || outBuf);
            return;
          }
          const detail = errBuf.trim() || outBuf.trim() || `exit code ${code ?? sig ?? "unknown"}`;
          reject(new Error(detail));
        });
      });
      if (codexOutFile) {
        const lastMsg = await fsPromises.readFile(codexOutFile, "utf8").catch(() => "");
        if (lastMsg.trim()) {
          return lastMsg.trim();
        }
      }
      return stdout;
    } finally {
      if (codexOutFile) {
        await fsPromises.rm(codexOutFile, { force: true }).catch(() => {});
      }
    }
  }
}

export type { UserBotRecord };
