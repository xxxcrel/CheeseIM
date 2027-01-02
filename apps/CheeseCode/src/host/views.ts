import * as crypto from "node:crypto";
import * as fs from "node:fs/promises";
import * as os from "node:os";
import * as path from "node:path";
import * as vscode from "vscode";
import {
  ContentType,
  formatMediaPreview,
  parseAttachmentPayload,
  type ConversationRecord,
  type MessageRecord,
} from "@cheeseim/sdk";
import {
  PROTOCOL_VERSION,
  parseWebviewToHostMessage,
  type AgentThreadMetaPayload,
  type AttachmentKind,
  type AttachmentProjection,
  type ConversationActionKind,
  type ConversationDetailPayload,
  type ConversationProjection,
  type GroupDetailProjection,
  type GroupMemberActionKind,
  type GroupMemberProjection,
  type HostErrorAction,
  type HostToWebviewMessage,
  type LiveAgentTurnPayload,
  type MessageDeliveryState,
  type MessageProjection,
  type RosterPayload,
  type SessionStatusPayload,
  type SettingsStatePayload,
  type SharePreviewProjection,
  type ViewKind,
  type WebviewToHostMessage,
} from "../shared/events";
import type { AgentDaemonClient, AgentDaemonEvent } from "./agentDaemonClient";
import {
  readEffectiveTrustedBotUserIds,
  updateTrustedBotUserId,
} from "./trustedBots";
import {
  normalizeTrustedDomains,
  parseTrustedHostingLink,
  parseTrustedHostingUrl,
} from "../shared/linkParser";
import type {
  ActiveProjectContext,
  GitReadOnlyAdapter,
  ProjectGroupService,
  SessionService,
  SharePreviewSink,
  ShareService,
} from "./contracts";

interface DraftEntry {
  version: number;
  text: string;
}

interface ViewState {
  readonly viewKind: ViewKind;
  binding: number;
  revision: number;
  conversationId: string | null;
  conversationTitle: string;
  visible: boolean;
  focused: boolean;
  atBottom: boolean;
  renderedMaxSeq: number;
  lastMessagesRevision: number;
  hasMore: boolean;
  reachedLocalLimit: boolean;
  loadingOlder: boolean;
  olderError?: string;
  lastPreview: SharePreviewProjection | null;
  lastAvatarDataUrl?: string | null;
  postMessage(message: HostToWebviewMessage): PromiseLike<boolean>;
  readonly inFlightRequests: Set<string>;
}

export interface ViewsControllerDeps {
  extensionUri: vscode.Uri;
  globalState?: vscode.Memento;
  session: SessionService;
  projects: ProjectGroupService;
  git: GitReadOnlyAdapter;
  share: ShareService;
  outputChannel: vscode.OutputChannel;
  onManageProjectGroups: () => Promise<void>;
  onShareCommit: (preferredConversationId?: string) => Promise<void>;
  onShareDiff?: (preferredConversationId?: string) => Promise<void>;
  onShareLog: (preferredConversationId?: string) => Promise<void>;
  onSetupLocalAgent?: (groupId?: string) => Promise<void>;
  onRenameBot?: (botUserId: string, displayName: string) => Promise<void>;
  onDeleteBot?: (botUserId: string) => Promise<void>;
  agentDaemon?: AgentDaemonClient;
}

const INLINE_MEDIA_MAX_BYTES = 6 * 1024 * 1024;
const INLINE_MEDIA_CACHE_LIMIT = 48;

function resolveAttachmentKind(
  contentType: number,
  mimeType?: string,
  fileName?: string,
): AttachmentKind {
  if (contentType === ContentType.IMAGE) return "image";
  if (contentType === ContentType.VOICE) return "voice";
  if (contentType === ContentType.VIDEO) return "video";
  if (contentType === ContentType.FILE) return "file";
  const lowerMime = (mimeType || "").toLowerCase();
  if (lowerMime.startsWith("image/")) return "image";
  if (lowerMime.startsWith("audio/")) return "voice";
  if (lowerMime.startsWith("video/")) return "video";
  const lowerName = (fileName || "").toLowerCase();
  if (/\.(png|jpe?g|gif|webp|bmp)$/.test(lowerName)) return "image";
  if (/\.(mp3|wav|ogg|m4a|amr|aac|webm)$/.test(lowerName)) return "voice";
  if (/\.(mp4|mov|mkv)$/.test(lowerName)) return "video";
  return "file";
}

function toSafeNonNegInt(value: unknown): number | undefined {
  if (typeof value !== "number" || !Number.isFinite(value) || value < 0) {
    return undefined;
  }
  return Math.floor(value);
}

function extractAttachmentProjection(
  msg: Pick<MessageRecord, "contentType" | "text" | "revoked">,
): AttachmentProjection | undefined {
  if (msg.revoked || !msg.text) {
    return undefined;
  }
  let parsed = parseAttachmentPayload(msg.contentType, msg.text);
  if (!parsed) {
    const trimmed = msg.text.trim();
    if (trimmed.startsWith("{") && trimmed.includes('"attachmentId"')) {
      try {
        const candidate = JSON.parse(trimmed) as Record<string, unknown>;
        if (
          candidate &&
          typeof candidate.attachmentId === "string" &&
          candidate.attachmentId.trim()
        ) {
          parsed = {
            attachmentId: candidate.attachmentId.trim(),
            fileName:
              typeof candidate.fileName === "string" ? candidate.fileName : undefined,
            mimeType:
              typeof candidate.mimeType === "string" ? candidate.mimeType : undefined,
            fileSize:
              typeof candidate.fileSize === "number" ? candidate.fileSize : undefined,
            width: typeof candidate.width === "number" ? candidate.width : undefined,
            height:
              typeof candidate.height === "number" ? candidate.height : undefined,
            durationMs:
              typeof candidate.durationMs === "number"
                ? candidate.durationMs
                : undefined,
          };
        }
      } catch {
        return undefined;
      }
    }
  }
  if (!parsed) {
    return undefined;
  }
  const kind = resolveAttachmentKind(
    msg.contentType,
    parsed.mimeType,
    parsed.fileName,
  );
  const projection: AttachmentProjection = {
    kind,
    attachmentId: parsed.attachmentId,
  };
  if (parsed.fileName) projection.fileName = parsed.fileName.slice(0, 512);
  if (parsed.mimeType) projection.mimeType = parsed.mimeType.slice(0, 256);
  const fileSize = toSafeNonNegInt(parsed.fileSize);
  if (fileSize !== undefined) projection.fileSize = fileSize;
  const width = toSafeNonNegInt(parsed.width);
  if (width !== undefined) projection.width = width;
  const height = toSafeNonNegInt(parsed.height);
  if (height !== undefined) projection.height = height;
  const durationMs = toSafeNonNegInt(parsed.durationMs);
  if (durationMs !== undefined) projection.durationMs = durationMs;
  return projection;
}

function isSafeInlineMime(mimeType: string): boolean {
  const clean = mimeType.split(";")[0].trim().toLowerCase();
  if (clean === "image/svg+xml") {
    return false;
  }
  return /^(?:image|audio|video)\/[a-z0-9.+-]+$/i.test(clean);
}

function mapDeliveryState(state: MessageRecord["deliveryState"]): MessageDeliveryState {
  switch (state) {
    case "sending":
    case "broker_accepted":
    case "sent":
    case "committed":
    case "delivered":
    case "read":
    case "failed":
      return state;
    default:
      return "sent";
  }
}

export function buildWebviewHtml(
  webview: vscode.Webview,
  extensionUri: vscode.Uri,
  viewKind: ViewKind,
): string {
  const nonce = crypto.randomBytes(16).toString("hex");
  const scriptUri = webview.asWebviewUri(
    vscode.Uri.joinPath(extensionUri, "dist", "webview", "assets", "webview.js"),
  );
  const styleUri = webview.asWebviewUri(
    vscode.Uri.joinPath(extensionUri, "dist", "webview", "assets", "webview.css"),
  );
  const csp = [
    "default-src 'none'",
    `img-src ${webview.cspSource} data:`,
    `media-src ${webview.cspSource} data:`,
    `style-src ${webview.cspSource}`,
    `font-src ${webview.cspSource}`,
    `script-src 'nonce-${nonce}'`,
    "connect-src 'none'",
    "frame-src 'none'",
    "object-src 'none'",
  ].join("; ");

  return [
    "<!DOCTYPE html>",
    '<html lang="zh-CN">',
    "<head>",
    '<meta charset="UTF-8">',
    `<meta http-equiv="Content-Security-Policy" content="${csp}">`,
    '<meta name="viewport" content="width=device-width, initial-scale=1.0">',
    "<title>CheeseIM</title>",
    `<link rel="stylesheet" href="${styleUri.toString()}">`,
    "</head>",
    "<body>",
    `<div id="root" data-view="${viewKind}"></div>`,
    `<script nonce="${nonce}" type="module" src="${scriptUri.toString()}"></script>`,
    "</body>",
    "</html>",
  ].join("\n");
}

function maxPositiveSeq(messages: readonly MessageRecord[]): number {
  let max = 0;
  for (const m of messages) {
    if (m.seq > max) {
      max = m.seq;
    }
  }
  return max;
}

export class ViewsController implements SharePreviewSink, vscode.Disposable {
  private readonly deps: ViewsControllerDeps;
  private readonly disposables: vscode.Disposable[] = [];

  private conversationsView: vscode.WebviewView | null = null;
  private sideChatView: vscode.WebviewView | null = null;
  private settingsPanel: vscode.WebviewPanel | null = null;
  private settingsGeneration = 0;
  private settingsPhase?: SessionStatusPayload["phase"];
  private settingsState?: SettingsStatePayload;
  private chatPanel: vscode.WebviewPanel | null = null;

  private readonly viewStates = new Map<ViewKind, ViewState>();
  private readonly viewDisposables = new Map<ViewKind, vscode.Disposable[]>();

  private readonly drafts = new Map<string, DraftEntry>();
  private readonly draftOwnerByConv = new Map<string, ViewKind>();
  private readonly inlineMediaCache = new Map<string, { mimeType: string; dataUrl: string }>();
  private lastKnownEpoch: number;
  private activeReadViewKind: ViewKind | null = null;
  private cachedProjectContext: ActiveProjectContext | null = null;
  private globalPreview: SharePreviewProjection | null = null;
  private agentThreads: AgentThreadMetaPayload[] = [];
  private readonly liveAgentTurns = new Map<string, LiveAgentTurnPayload>();
  private agentDaemonConnected = false;
  private agentHostKind?: "cheesedesk" | "cheeseagentd";
  private windowFocused: boolean;
  private disposed = false;

  readonly conversationsProvider: vscode.WebviewViewProvider;
  readonly sideChatProvider: vscode.WebviewViewProvider;

  constructor(deps: ViewsControllerDeps) {
    this.deps = deps;
    this.lastKnownEpoch = deps.session.getEpoch();
    this.windowFocused = vscode.window.state.focused;

    this.conversationsProvider = {
      resolveWebviewView: (webviewView) => {
        this.attachConversationsView(webviewView);
      },
    };

    this.sideChatProvider = {
      resolveWebviewView: (webviewView) => {
        this.attachSideChatView(webviewView);
      },
    };

    this.disposables.push(
      deps.session.onStateChange(() => {
        this.handleSessionStateChanged();
      }),
      ...(typeof deps.session.onRosterChange === "function"
        ? [
            deps.session.onRosterChange(() => {
              this.handleRosterChanged();
            }),
          ]
        : []),
      deps.session.onMessagesChange((conversationId) => {
        this.handleMessagesChanged(conversationId);
      }),
      deps.projects.onDidChangeBindings(() => {
        // Project switch isolation (§1.1 #4): refresh list pinning/grouping ONLY;
        // NEVER switch open chat views, drafts, or send targets.
        void this.refreshProjectContextAndPushList();
      }),
      vscode.workspace.onDidChangeConfiguration((event) => {
        if (
          !event.affectsConfiguration("cheeseim.sendKey") &&
          !event.affectsConfiguration("cheeseim.density") &&
          !event.affectsConfiguration("cheeseim.trustedHostingDomains") &&
          !event.affectsConfiguration("cheeseim.trustedBotUserIds")
        ) {
          return;
        }
        for (const state of this.viewStates.values()) this.pushSessionStatus(state);
        const settings = this.viewStates.get("settings");
        if (settings && this.settingsState) {
          Object.assign(this.settingsState, this.readPreferences());
          this.postToView(settings, "settingsState", this.settingsState);
        }
      }),
      vscode.window.onDidChangeWindowState((state) => {
        this.windowFocused = state.focused;
        if (!state.focused) {
          this.revokeReadQualification();
        } else {
          this.evaluateReadQualification();
        }
      }),
      ...(deps.agentDaemon
        ? [
            deps.agentDaemon.onEvent((evt) => {
              this.handleAgentDaemonEvent(evt);
            }),
          ]
        : []),
    );

    void this.refreshProjectContextOnly();
    if (deps.agentDaemon) {
      void this.syncAgentWorkbench();
    }
  }

  private log(op: string): void {
    this.deps.outputChannel.appendLine(`[views] ${op}`);
  }

  private getWebviewOptions(): vscode.WebviewOptions {
    return {
      enableScripts: true,
      enableCommandUris: false,
      localResourceRoots: [
        vscode.Uri.joinPath(this.deps.extensionUri, "dist", "webview"),
      ],
    };
  }

  private disposeViewSubscriptions(viewKind: ViewKind): void {
    const list = this.viewDisposables.get(viewKind);
    if (list) {
      for (const d of list) {
        d.dispose();
      }
      this.viewDisposables.delete(viewKind);
    }
  }

  private makeViewState(
    viewKind: ViewKind,
    postMessage: (message: HostToWebviewMessage) => PromiseLike<boolean>,
    preserveConversationFrom?: ViewState,
  ): ViewState {
    return {
      viewKind,
      binding: (preserveConversationFrom?.binding ?? 0) + 1,
      revision: 0,
      conversationId: preserveConversationFrom?.conversationId ?? null,
      conversationTitle: preserveConversationFrom?.conversationTitle ?? "",
      visible: true,
      focused: false,
      atBottom: false,
      renderedMaxSeq: 0,
      lastMessagesRevision: 0,
      hasMore: true,
      reachedLocalLimit: false,
      loadingOlder: false,
      olderError: undefined,
      lastPreview: this.globalPreview,
      postMessage,
      inFlightRequests: new Set<string>(),
    };
  }

  private attachConversationsView(webviewView: vscode.WebviewView): void {
    this.disposeViewSubscriptions("conversations");
    this.conversationsView = webviewView;
    webviewView.webview.options = this.getWebviewOptions();
    webviewView.webview.html = buildWebviewHtml(
      webviewView.webview,
      this.deps.extensionUri,
      "conversations",
    );

    const state = this.makeViewState("conversations", (msg) =>
      webviewView.webview.postMessage(msg),
    );
    state.visible = webviewView.visible;
    this.viewStates.set("conversations", state);

    const subs: vscode.Disposable[] = [
      webviewView.webview.onDidReceiveMessage((raw) => {
        void this.handleIncomingMessage("conversations", raw);
      }),
      webviewView.onDidChangeVisibility(() => {
        const s = this.viewStates.get("conversations");
        if (!s) return;
        s.visible = webviewView.visible;
        if (webviewView.visible) {
          this.pushSessionStatus(s);
          this.pushConversations(s);
          this.pushRoster(s);
        }
      }),
      webviewView.onDidDispose(() => {
        this.disposeViewSubscriptions("conversations");
        if (this.conversationsView === webviewView) {
          this.conversationsView = null;
          this.viewStates.delete("conversations");
        }
      }),
    ];
    this.viewDisposables.set("conversations", subs);

    this.updateBadge();
    void this.deps.session.ensureStarted();
  }

  private attachSideChatView(webviewView: vscode.WebviewView): void {
    this.disposeViewSubscriptions("sideChat");
    const prev = this.viewStates.get("sideChat");
    this.sideChatView = webviewView;
    webviewView.webview.options = this.getWebviewOptions();
    webviewView.webview.html = buildWebviewHtml(
      webviewView.webview,
      this.deps.extensionUri,
      "sideChat",
    );

    const state = this.makeViewState(
      "sideChat",
      (msg) => webviewView.webview.postMessage(msg),
      prev,
    );
    state.visible = webviewView.visible;
    this.viewStates.set("sideChat", state);

    const subs: vscode.Disposable[] = [
      webviewView.webview.onDidReceiveMessage((raw) => {
        void this.handleIncomingMessage("sideChat", raw);
      }),
      webviewView.onDidChangeVisibility(() => {
        const s = this.viewStates.get("sideChat");
        if (!s) return;
        s.visible = webviewView.visible;
        if (webviewView.visible) {
          this.hydrateChatView(s);
          this.evaluateReadQualification();
        } else if (this.activeReadViewKind === "sideChat") {
          this.revokeReadQualification();
        }
      }),
      webviewView.onDidDispose(() => {
        this.disposeViewSubscriptions("sideChat");
        if (this.activeReadViewKind === "sideChat") {
          this.revokeReadQualification();
        }
        this.releaseDraftOwnership("sideChat");
        if (this.sideChatView === webviewView) {
          this.sideChatView = null;
        }
      }),
    ];
    this.viewDisposables.set("sideChat", subs);

    void this.deps.session.ensureStarted();
  }

  /** 在编辑区打开独立的账户与偏好设置。 */
  openSettingsPanel(): void {
    if (this.settingsPanel) {
      this.settingsPanel.reveal(vscode.ViewColumn.One, false);
      return;
    }
    const panel = vscode.window.createWebviewPanel("cheeseim.settings", "CheeseIM 设置", vscode.ViewColumn.One, {
      ...this.getWebviewOptions(),
      retainContextWhenHidden: true,
    });
    this.settingsPanel = panel;
    const state = this.makeViewState("settings", message => panel.webview.postMessage(message));
    this.viewStates.set("settings", state);
    this.viewDisposables.set("settings", [
      panel.webview.onDidReceiveMessage(raw => { void this.handleIncomingMessage("settings", raw); }),
      panel.onDidDispose(() => {
        this.disposeViewSubscriptions("settings");
        this.settingsPanel = null;
        this.viewStates.delete("settings");
        this.settingsState = undefined;
        this.settingsGeneration++;
      }),
    ]);
    panel.webview.html = buildWebviewHtml(panel.webview, this.deps.extensionUri, "settings");
    void this.deps.session.ensureStarted();
  }

  private readPreferences(): Pick<SettingsStatePayload, "sendKey" | "density"> {
    const config = vscode.workspace.getConfiguration("cheeseim");
    return {
      sendKey: config.get<string>("sendKey") === "mod+enter" ? "mod+enter" : "enter",
      density: config.get<string>("density") === "compact" ? "compact" : "comfortable",
    };
  }

  private async loadSettings(state: ViewState, notice?: string): Promise<void> {
    const session = this.deps.session;
    const epoch = session.getEpoch();
    const generation = ++this.settingsGeneration;
    const snap = session.getSnapshot();
    const diag = session.getDiagnostics?.();
    this.settingsPhase = snap.phase;
    const payload: SettingsStatePayload = {
      ...this.readPreferences(), userId: snap.userId, displayName: snap.displayName,
      avatarDataUrl: session.getAvatarDataUrl?.(), deviceId: diag?.deviceId,
      devices: this.settingsState?.devices ?? [], receiveOpt: this.settingsState?.receiveOpt ?? 0,
      loading: session.isConnected(), notice,
      diagnostics: [
        { label: "连接状态", value: snap.phase },
        { label: "往返延迟", value: diag?.latencyMs == null ? "—" : `${diag.latencyMs} ms` },
        { label: "WS 端点", value: snap.endpoints?.wsUrl.split("?")[0] || "未配置", fullWidth: true },
        { label: "HTTP 端点", value: snap.endpoints?.apiBaseUrl || "未配置", fullWidth: true },
        { label: "缓存消息", value: String(diag?.cachedMessageCount ?? 0) },
        { label: "重连次数", value: String(diag?.reconnectAttempts ?? 0) },
      ],
    };
    this.settingsState = payload;
    this.postToView(state, "settingsState", payload);
    if (!payload.loading) return;
    const [profile, prefs, devices] = await Promise.allSettled([
      session.getMyProfile?.(), session.getUserSettings?.(), session.listOnlineDevices?.(),
    ]);
    if (epoch !== session.getEpoch() || generation !== this.settingsGeneration) return;
    if (profile.status === "fulfilled" && profile.value) {
      payload.displayName = profile.value.nickname || snap.displayName;
      payload.avatarDataUrl = session.getAvatarDataUrl?.();
    }
    if (prefs.status === "fulfilled" && prefs.value) {
      const opt = prefs.value.receiveOpt;
      if (opt === 0 || opt === 1 || opt === 2) payload.receiveOpt = opt;
    }
    if (devices.status === "fulfilled" && devices.value) {
      payload.devices = devices.value.map(({ deviceId, platformName, connectedAt, lastActiveTime, current }) =>
        ({ deviceId, platformName, connectedAt, lastActiveTime, current }));
    }
    const failed = [profile, prefs, devices].flatMap((r, i) =>
      r.status === "rejected" ? [["个人资料", "消息策略", "在线设备"][i]] : []);
    if (failed.length) payload.error = `读取${failed.join("、")}失败，请刷新重试`;
    payload.loading = false;
    Object.assign(payload, this.readPreferences());
    this.postToView(state, "settingsState", payload);
  }

  private ensureChatPanel(title = "CheeseIM 聊天"): ViewState {
    if (this.chatPanel) {
      this.chatPanel.title = title;
      this.chatPanel.reveal(vscode.ViewColumn.One, false);
      const existing = this.viewStates.get("chat");
      if (existing) {
        return existing;
      }
    }

    const panel = vscode.window.createWebviewPanel(
      "cheeseim.chat",
      title,
      vscode.ViewColumn.One,
      {
        enableScripts: true,
        enableCommandUris: false,
        retainContextWhenHidden: true,
        localResourceRoots: [
          vscode.Uri.joinPath(this.deps.extensionUri, "dist", "webview"),
        ],
      },
    );
    panel.webview.html = buildWebviewHtml(
      panel.webview,
      this.deps.extensionUri,
      "chat",
    );
    this.chatPanel = panel;

    const prev = this.viewStates.get("chat");
    const state = this.makeViewState(
      "chat",
      (msg) => panel.webview.postMessage(msg),
      prev,
    );
    state.visible = panel.visible;
    this.viewStates.set("chat", state);

    const subs: vscode.Disposable[] = [
      panel.webview.onDidReceiveMessage((raw) => {
        void this.handleIncomingMessage("chat", raw);
      }),
      panel.onDidChangeViewState((e) => {
        const s = this.viewStates.get("chat");
        if (!s) return;
        s.visible = e.webviewPanel.visible;
        if (!e.webviewPanel.visible || !e.webviewPanel.active) {
          if (this.activeReadViewKind === "chat") {
            this.revokeReadQualification();
          }
        } else {
          this.hydrateChatView(s);
          this.evaluateReadQualification();
        }
      }),
      panel.onDidDispose(() => {
        this.disposeViewSubscriptions("chat");
        if (this.activeReadViewKind === "chat") {
          this.revokeReadQualification();
        }
        this.releaseDraftOwnership("chat");
        if (this.chatPanel === panel) {
          this.chatPanel = null;
          this.viewStates.delete("chat");
          this.syncActiveConversationToSidebar();
        }
      }),
    ];
    this.viewDisposables.set("chat", subs);
    return state;
  }

  async openConversationInView(
    conversationId: string,
    preferredView: "chat" | "sideChat" = "chat",
    title?: string,
  ): Promise<void> {
    await this.deps.session.ensureStarted();
    const conv = this.deps.session
      .getConversations()
      .find((c) => c.conversationId === conversationId);
    const resolvedTitle = title || conv?.title || conversationId;

    let state: ViewState;
    if (preferredView === "sideChat") {
      await vscode.commands.executeCommand("cheeseim.sideChat.focus");
      const existing = this.viewStates.get("sideChat");
      if (!existing) {
        return;
      }
      state = existing;
    } else {
      state = this.ensureChatPanel(resolvedTitle);
    }

    await this.bindViewToConversation(state, conversationId, resolvedTitle);
  }

  async focusChatForConversation(conversationId: string): Promise<void> {
    const conv = this.deps.session
      .getConversations()
      .find((c) => c.conversationId === conversationId);
    const title = conv?.title || conversationId;

    // If sideChat is already bound to this conversation and visible, prefer it.
    const sideState = this.viewStates.get("sideChat");
    if (sideState && sideState.visible && sideState.conversationId === conversationId) {
      this.sideChatView?.show(false);
      return;
    }

    await this.openConversationInView(conversationId, "chat", title);
  }

  async openSideChatCommand(): Promise<void> {
    await this.deps.session.ensureStarted();
    await vscode.commands.executeCommand("cheeseim.sideChat.focus");
    const sideState = this.viewStates.get("sideChat");
    if (sideState) {
      this.hydrateChatView(sideState);
    }
  }

  async switchConversationCommand(): Promise<void> {
    await this.deps.session.ensureStarted();
    const snap = this.deps.session.getSnapshot();
    if (snap.phase !== "connected") {
      const choice = await vscode.window.showInformationMessage(
        "CheeseIM 尚未登录或连接，请先登录。",
        "登录",
      );
      if (choice === "登录") {
        await this.deps.session.signInInteractive();
      }
      return;
    }

    const conversations = this.deps.session.getConversations();
    if (conversations.length === 0) {
      void vscode.window.showInformationMessage("当前暂无可用会话。");
      return;
    }

    const binding = this.cachedProjectContext?.binding;
    const boundIds = new Set(binding?.groupIds ?? []);
    const defaultId = binding?.defaultGroupId ?? null;

    const items = conversations.map((c) => {
      const targetId = c.targetId;
      const isDefault = c.kind === "group" && defaultId !== null && targetId === defaultId;
      const isBound = c.kind === "group" && boundIds.has(targetId);
      const badge = isDefault ? "默认项目群" : isBound ? "项目群" : c.kind === "group" ? "群聊" : "单聊";
      const unread = c.unreadCount > 0 ? ` · ${c.unreadCount} 条未读` : "";
      return {
        label: c.title || targetId,
        description: `${badge}${unread}`,
        detail: c.lastMessagePreview || undefined,
        conversationId: c.conversationId,
      };
    });

    const picked = await vscode.window.showQuickPick(items, {
      title: "CheeseIM: 切换会话",
      placeHolder: "选择要打开的单聊或群聊会话",
      matchOnDescription: true,
      matchOnDetail: true,
    });
    if (!picked) {
      return;
    }

    await this.openConversationInView(picked.conversationId, "chat", picked.label);
  }

  async createGroupCommand(): Promise<void> {
    const created = await this.deps.session.createGroupInteractive();
    if (!created) {
      return;
    }
    const conversationId = created.groupId.startsWith("g:")
      ? created.groupId
      : `g:${created.groupId}`;
    await this.openConversationInView(
      conversationId,
      "chat",
      created.groupName || created.groupId,
    );
  }

  async startDirectChatCommand(): Promise<void> {
    const started = await this.deps.session.startDirectChatInteractive();
    if (!started) {
      return;
    }
    await this.openConversationInView(started.conversationId, "chat", started.title);
  }

  showPreview(preview: SharePreviewProjection | null): void {
    this.globalPreview = preview;
    for (const viewKind of ["chat", "sideChat"] as const) {
      const state = this.viewStates.get(viewKind);
      if (!state) continue;
      const matches =
        preview === null || state.conversationId === preview.targetConversationId;
      state.lastPreview = matches ? preview : null;
      this.postToView(state, "sharePreview", { preview: state.lastPreview });
    }
  }

  private async refreshProjectContextOnly(): Promise<void> {
    try {
      this.cachedProjectContext = await this.deps.projects.getActiveContext();
    } catch {
      this.cachedProjectContext = null;
    }
  }

  private async refreshProjectContextAndPushList(): Promise<void> {
    await this.refreshProjectContextOnly();
    const listState = this.viewStates.get("conversations");
    if (listState) {
      this.pushSessionStatus(listState);
      this.pushConversations(listState);
    }
    for (const kind of ["chat", "sideChat"] as const) {
      const s = this.viewStates.get(kind);
      if (s) {
        this.pushSessionStatus(s);
        if (s.conversationId) {
          this.pushConversationDetailBase(s, false);
        }
      }
    }
    this.updateBadge();
  }

  private handleSessionStateChanged(): void {
    const currentEpoch = this.deps.session.getEpoch();
    if (currentEpoch !== this.lastKnownEpoch) {
      this.lastKnownEpoch = currentEpoch;
      this.settingsGeneration++;
      this.settingsState = undefined;
      this.settingsPhase = undefined;
      this.drafts.clear();
      this.draftOwnerByConv.clear();
      this.inlineMediaCache.clear();
      this.globalPreview = null;
      this.revokeReadQualification();
      for (const state of this.viewStates.values()) {
        state.binding += 1;
        state.conversationId = null;
        state.conversationTitle = "";
        state.renderedMaxSeq = 0;
        state.lastPreview = null;
        state.lastAvatarDataUrl = undefined;
        state.inFlightRequests.clear();
      }
    }

    this.updateBadge();
    for (const state of this.viewStates.values()) {
      this.pushSessionStatus(state);
      if (state.viewKind === "settings") {
        if (this.settingsPhase !== this.deps.session.getSnapshot().phase) void this.loadSettings(state);
      } else if (state.viewKind === "conversations") {
        this.pushConversations(state);
        this.pushRoster(state);
      } else {
        if (state.viewKind === "sideChat") {
          this.pushConversations(state);
          this.pushRoster(state);
        }
        if (state.conversationId) {
          this.pushDraftState(state, state.conversationId, false);
        }
      }
    }
    this.evaluateReadQualification();
  }

  private handleRosterChanged(): void {
    for (const kind of ["conversations", "sideChat"] as const) {
      const state = this.viewStates.get(kind);
      if (state) {
        this.pushRoster(state);
      }
    }
  }

  private handleMessagesChanged(conversationId: string): void {
    for (const kind of ["chat", "sideChat"] as const) {
      const state = this.viewStates.get(kind);
      if (state && state.conversationId === conversationId) {
        this.pushMessages(state);
      }
    }
    this.evaluateReadQualification();
  }

  private updateBadge(): void {
    if (!this.conversationsView) {
      return;
    }
    const total = this.computeUnreadTotal();
    if (total > 0) {
      this.conversationsView.badge = {
        value: total,
        tooltip: `${total} 条未读消息`,
      };
    } else {
      this.conversationsView.badge = undefined;
    }
  }

  private computeUnreadTotal(): number {
    const seen = new Set<string>();
    let total = 0;
    for (const c of this.deps.session.getConversations()) {
      if (seen.has(c.conversationId)) continue;
      seen.add(c.conversationId);
      if (c.unreadCount > 0) {
        total += c.unreadCount;
      }
    }
    return total;
  }

  private readTrustedHostingDomains(): string[] {
    const raw = vscode.workspace
      .getConfiguration("cheeseim")
      .get<string[]>("trustedHostingDomains");
    return normalizeTrustedDomains(raw);
  }

  private readTrustedBotUserIds(): string[] {
    return readEffectiveTrustedBotUserIds(this.deps.globalState);
  }

  private buildSessionStatus(): SessionStatusPayload {
    const snap = this.deps.session.getSnapshot();
    const binding = this.cachedProjectContext?.binding ?? null;
    return {
      ...this.readPreferences(),
      phase: snap.phase,
      userId: snap.userId,
      displayName: snap.displayName,
      apiBaseUrl: snap.endpoints?.apiBaseUrl,
      wsUrl: snap.endpoints?.wsUrl.split("?")[0],
      endpointsConfigured: snap.endpointsConfigured,
      workspaceTrusted: vscode.workspace.isTrusted,
      gitAvailable: this.deps.git.isGitAvailable(),
      activeProjectLabel: this.cachedProjectContext?.displayLabel,
      activeRepoKey: this.cachedProjectContext?.repoKey,
      boundGroupIds: binding ? [...binding.groupIds] : [],
      defaultGroupId: binding?.defaultGroupId ?? null,
      unreadTotal: this.computeUnreadTotal(),
      errorMessage: snap.errorMessage,
      canRetry: snap.canRetry,
      trustedHostingDomains: this.readTrustedHostingDomains(),
      trustedBotUserIds: this.readTrustedBotUserIds(),
    };
  }

  private projectConversations(): ConversationProjection[] {
    const binding = this.cachedProjectContext?.binding ?? null;
    const boundIds = new Set(binding?.groupIds ?? []);
    const defaultId = binding?.defaultGroupId ?? null;

    const projections: ConversationProjection[] = this.deps.session
      .getConversations()
      .filter(
        (c): c is ConversationRecord & { kind: "direct" | "group" } =>
          c.kind === "direct" || c.kind === "group",
      )
      .map((c) => {
        const isProjectGroup = c.kind === "group" && boundIds.has(c.targetId);
        const isDefaultProjectGroup =
          c.kind === "group" && defaultId !== null && c.targetId === defaultId;
        return {
          conversationId: c.conversationId,
          kind: c.kind,
          title: c.title || c.targetId,
          targetId: c.targetId,
          lastMessagePreview: c.lastMessagePreview || "",
          lastMessageTime: Math.max(0, Math.floor(c.lastMessageTime || 0)),
          unreadCount: Math.max(0, Math.floor(c.unreadCount || 0)),
          pinned: Boolean(c.pinned),
          receiveOpt:
            c.receiveOpt === 1 || c.receiveOpt === 2 ? c.receiveOpt : 0,
          isProjectGroup,
          isDefaultProjectGroup,
        };
      });

    // Sort: default project group -> project groups -> pinned -> latest message time.
    projections.sort((a, b) => {
      if (a.isDefaultProjectGroup !== b.isDefaultProjectGroup) {
        return a.isDefaultProjectGroup ? -1 : 1;
      }
      if (a.isProjectGroup !== b.isProjectGroup) {
        return a.isProjectGroup ? -1 : 1;
      }
      if (a.pinned !== b.pinned) {
        return a.pinned ? -1 : 1;
      }
      if (a.lastMessageTime !== b.lastMessageTime) {
        return b.lastMessageTime - a.lastMessageTime;
      }
      return a.conversationId.localeCompare(b.conversationId);
    });
    return projections;
  }

  private projectMessages(conversationId: string): MessageProjection[] {
    const snap = this.deps.session.getSnapshot();
    const selfId = snap.userId ?? "";
    const conv = this.deps.session
      .getConversations()
      .find((c) => c.conversationId === conversationId);
    const groupDismissed = Boolean(conv && conv.kind === "group" && conv.dismissed);

    return this.deps.session.getMessages(conversationId).map((m) => {
      const isSelf = Boolean(selfId && m.senderId === selfId);
      const deliveryState = mapDeliveryState(m.deliveryState);
      const attachment = extractAttachmentProjection(m);
      const displayText = m.revoked
        ? ""
        : attachment
          ? formatMediaPreview(
              m.contentType ||
                (attachment.kind === "image"
                  ? ContentType.IMAGE
                  : attachment.kind === "voice"
                    ? ContentType.VOICE
                    : attachment.kind === "video"
                      ? ContentType.VIDEO
                      : ContentType.FILE),
              m.text || "",
            )
          : m.text || "";
      return {
        localId: m.localId,
        serverMsgId: m.serverMsgId || undefined,
        clientMsgId: m.clientMsgId || undefined,
        conversationId: m.conversationId,
        senderId: m.senderId,
        senderName: m.senderName || m.senderId,
        seq: Math.max(0, Math.floor(m.seq || 0)),
        sendTime: Math.max(0, Math.floor(m.sendTime || 0)),
        text: displayText,
        replyToMsgId: m.revoked ? undefined : m.replyToMsgId,
        replyToPreview: m.revoked ? undefined : m.replyToPreview?.slice(0, 512),
        deliveryState,
        isSelf,
        revoked: Boolean(m.revoked),
        revokeOperatorName: m.revokeOperatorName || undefined,
        failReason: m.errorReason || undefined,
        canRetry:
          isSelf &&
          deliveryState === "failed" &&
          !m.revoked &&
          !groupDismissed &&
          Boolean(m.clientMsgId),
        attachment,
      };
    });
  }

  private nextEnvelope(state: ViewState) {
    state.revision += 1;
    return {
      v: PROTOCOL_VERSION,
      epoch: this.deps.session.getEpoch(),
      binding: state.binding,
      revision: state.revision,
    };
  }

  private postToView(
    state: ViewState,
    type: HostToWebviewMessage["type"],
    payload: HostToWebviewMessage["payload"],
  ): number {
    const env = this.nextEnvelope(state);
    const msg = {
      ...env,
      type,
      payload,
    } as HostToWebviewMessage;
    void state.postMessage(msg);
    return env.revision;
  }

  private pushSessionStatus(state: ViewState): void {
    const status = this.buildSessionStatus();
    if (state.viewKind === "conversations") {
      const avatar = this.deps.session.getAvatarDataUrl?.() ?? null;
      if (state.lastAvatarDataUrl !== avatar) {
        status.avatarDataUrl = avatar;
        state.lastAvatarDataUrl = avatar;
      }
    }
    this.postToView(state, "sessionStatus", status);
  }

  private pushAgentWorkbench(state: ViewState): void {
    this.postToView(state, "agentWorkbench", {
      threads: this.agentThreads,
      liveTurns: Array.from(this.liveAgentTurns.values()),
      daemonConnected: this.agentDaemonConnected,
      hostKind: this.agentHostKind,
    });
  }

  private broadcastAgentWorkbench(): void {
    for (const s of this.viewStates.values()) {
      if (s.viewKind !== "settings") {
        this.pushAgentWorkbench(s);
      }
    }
  }

  private async syncAgentWorkbench(): Promise<void> {
    if (!this.deps.agentDaemon) return;
    try {
      const runtime = await this.deps.agentDaemon.ensureConnected(false);
      this.agentDaemonConnected = runtime !== null;
      this.agentHostKind = runtime?.hostKind;
      if (runtime) {
        const list = await this.deps.agentDaemon.listThreads();
        this.agentThreads = list.map((t) => ({
          conversationId: t.conversationId,
          title: t.title,
          repoRoot: t.repoRoot,
          worktreePath: t.worktreePath,
          branchName: t.branchName,
          activeAgentId: t.activeAgentId,
          permissionMode: t.permissionMode,
          useWorktree: t.useWorktree,
        }));
      }
    } catch {
      this.agentDaemonConnected = false;
    }
    this.broadcastAgentWorkbench();
  }

  private handleAgentDaemonEvent(evt: AgentDaemonEvent): void {
    if (evt.type === "runtime_yielding") {
      this.agentDaemonConnected = false;
      this.agentHostKind = undefined;
      this.broadcastAgentWorkbench();
      return;
    }
    const rt = this.deps.agentDaemon?.getRuntime();
    this.agentDaemonConnected = rt !== null && rt !== undefined;
    this.agentHostKind = rt?.hostKind;

    if (evt.type === "worktree_changed") {
      void this.syncAgentWorkbench();
      return;
    }
    if (!evt.taskId || !evt.conversationId) {
      return;
    }
    const existing: LiveAgentTurnPayload = this.liveAgentTurns.get(evt.taskId) ?? {
      taskId: evt.taskId,
      conversationId: evt.conversationId,
      agentName: typeof evt.payload?.agentName === "string" ? evt.payload.agentName : "Agent",
      streamingText: "",
      steps: [],
      status: "running",
    };

    if (evt.type === "turn_started") {
      existing.status = "running";
    } else if (evt.type === "text_delta" && typeof evt.payload?.delta === "string") {
      existing.streamingText += evt.payload.delta;
    } else if (evt.type === "tool_step" && typeof evt.payload?.label === "string") {
      const kind = typeof evt.payload?.kind === "string" ? evt.payload.kind : "tool";
      existing.steps = [...existing.steps.slice(-24), { kind, label: evt.payload.label }];
    } else if (evt.type === "permission_requested") {
      const nonce = typeof evt.payload?.nonce === "string" ? evt.payload.nonce : "";
      if (nonce) {
        existing.status = "waiting_approval";
        existing.pendingPermission = {
          nonce,
          toolName: typeof evt.payload?.toolName === "string" ? evt.payload.toolName : "tool",
          summary: typeof evt.payload?.summary === "string" ? evt.payload.summary : "请求执行敏感操作",
        };
      }
    } else if (evt.type === "permission_resolved") {
      existing.pendingPermission = undefined;
      existing.status = "running";
    } else if (evt.type === "turn_completed") {
      const st = evt.payload?.status;
      existing.status =
        st === "failed" || st === "cancelled" || st === "succeeded" ? st : "succeeded";
      existing.pendingPermission = undefined;
      // 终态保留短窗口供 IM 终态消息到达去重后清理
      const completedId = evt.taskId;
      setTimeout(() => {
        if (this.liveAgentTurns.get(completedId)?.status !== "running") {
          this.liveAgentTurns.delete(completedId);
          this.broadcastAgentWorkbench();
        }
      }, 6000);
    }
    this.liveAgentTurns.set(evt.taskId, existing);
    this.broadcastAgentWorkbench();
  }

  private getActiveConversationId(): string | undefined {
    return (
      this.viewStates.get("chat")?.conversationId ??
      this.viewStates.get("sideChat")?.conversationId ??
      undefined
    );
  }

  private syncActiveConversationToSidebar(): void {
    const listState = this.viewStates.get("conversations");
    if (listState) {
      this.pushConversations(listState);
    }
  }

  private pushConversations(state: ViewState): void {
    this.postToView(state, "conversations", {
      items: this.projectConversations(),
      loading:
        this.deps.session.getSnapshot().phase === "connecting" ||
        this.deps.session.getSnapshot().phase === "authenticating",
      activeConversationId: this.getActiveConversationId(),
    });
  }

  private projectRoster(): RosterPayload {
    const snap = this.deps.session.getSnapshot();
    const loading =
      snap.phase === "connecting" || snap.phase === "authenticating";
    if (typeof this.deps.session.getRoster !== "function") {
      return {
        friends: [],
        incomingRequests: [],
        outgoingRequests: [],
        groups: [],
        loading,
      };
    }
    const raw = this.deps.session.getRoster();
    const friends = [...raw.friends]
      .filter((f) => Boolean(f.userId))
      .map((f) => ({
        userId: f.userId,
        displayName: f.displayName || f.userId,
        pinned: Boolean(f.pinned),
      }))
      .sort((a, b) => {
        if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
        return a.displayName.localeCompare(b.displayName);
      });
    const incomingRequests = [...raw.incomingRequests]
      .filter((r) => Boolean(r.fromUserId) && Boolean(r.toUserId))
      .map((r) => ({
        fromUserId: r.fromUserId,
        toUserId: r.toUserId,
        requestMessage: r.requestMessage || "",
        status: Math.trunc(r.status || 0),
        createTime: Math.max(0, Math.floor(r.createTime || 0)),
      }))
      .sort((a, b) => b.createTime - a.createTime);
    const outgoingRequests = [...raw.outgoingRequests]
      .filter((r) => Boolean(r.fromUserId) && Boolean(r.toUserId))
      .map((r) => ({
        fromUserId: r.fromUserId,
        toUserId: r.toUserId,
        requestMessage: r.requestMessage || "",
        status: Math.trunc(r.status || 0),
        createTime: Math.max(0, Math.floor(r.createTime || 0)),
      }))
      .sort((a, b) => b.createTime - a.createTime);
    const groups = [...raw.groups]
      .filter((g) => Boolean(g.groupId))
      .map((g) => ({
        groupId: g.groupId,
        groupName: g.groupName || g.groupId,
      }))
      .sort((a, b) => a.groupName.localeCompare(b.groupName));

    return {
      friends,
      incomingRequests,
      outgoingRequests,
      groups,
      loading,
    };
  }

  private pushRoster(state: ViewState): void {
    this.postToView(state, "roster", this.projectRoster());
  }

  private pushMessages(state: ViewState): void {
    if (!state.conversationId) {
      return;
    }
    const conv = this.deps.session
      .getConversations()
      .find((c) => c.conversationId === state.conversationId);
    const kind: "direct" | "group" =
      conv?.kind === "group" || state.conversationId.startsWith("g:") ? "group" : "direct";
    const targetId = conv?.targetId ?? state.conversationId.slice(2);
    const title = conv?.title || state.conversationTitle || targetId;

    const rev = this.postToView(state, "messages", {
      conversationId: state.conversationId,
      title,
      kind,
      targetId,
      items: this.projectMessages(state.conversationId),
      hasMore: state.hasMore,
      reachedLocalLimit: state.reachedLocalLimit,
      loadingOlder: state.loadingOlder,
      olderError: state.olderError,
    });
    state.lastMessagesRevision = rev;
  }

  private buildConversationDetailBase(
    state: ViewState,
    loading: boolean,
    extras?: Partial<
      Pick<
        ConversationDetailPayload,
        "blocked" | "groupDetail" | "members" | "error"
      >
    >,
  ): ConversationDetailPayload | null {
    if (!state.conversationId) {
      return null;
    }
    const conv = this.deps.session
      .getConversations()
      .find((c) => c.conversationId === state.conversationId);
    const kind: "direct" | "group" =
      conv?.kind === "group" || state.conversationId.startsWith("g:")
        ? "group"
        : "direct";
    const targetId = conv?.targetId ?? state.conversationId.slice(2);
    const title = conv?.title || state.conversationTitle || targetId;
    const binding = this.cachedProjectContext?.binding ?? null;
    const boundIds = new Set(binding?.groupIds ?? []);
    const defaultId = binding?.defaultGroupId ?? null;
    const receiveOpt: 0 | 1 | 2 =
      conv?.receiveOpt === 1 || conv?.receiveOpt === 2 ? conv.receiveOpt : 0;

    return {
      conversationId: state.conversationId,
      kind,
      targetId,
      title,
      pinned: Boolean(conv?.pinned),
      receiveOpt,
      maxSeq: Math.max(0, Math.floor(conv?.maxSeq ?? 0)),
      readSeq: Math.max(0, Math.floor(conv?.readSeq ?? 0)),
      peerDeliveredSeq: Math.max(0, Math.floor(conv?.peerDeliveredSeq ?? 0)),
      peerReadSeq: Math.max(0, Math.floor(conv?.peerReadSeq ?? 0)),
      dismissed: conv?.dismissed ? true : undefined,
      blocked: extras?.blocked,
      isProjectGroup: kind === "group" && boundIds.has(targetId),
      isDefaultProjectGroup:
        kind === "group" && defaultId !== null && targetId === defaultId,
      groupDetail: extras?.groupDetail,
      members: extras?.members,
      loading,
      error: extras?.error,
    };
  }

  private pushConversationDetailBase(
    state: ViewState,
    loading: boolean,
    extras?: Partial<
      Pick<
        ConversationDetailPayload,
        "blocked" | "groupDetail" | "members" | "error"
      >
    >,
  ): void {
    const payload = this.buildConversationDetailBase(state, loading, extras);
    if (payload) {
      this.postToView(state, "conversationDetail", payload);
    }
  }

  private async loadAndPushConversationDetail(state: ViewState): Promise<void> {
    if (!state.conversationId) {
      return;
    }
    const convId = state.conversationId;
    const originEpoch = this.deps.session.getEpoch();
    const originBinding = state.binding;
    const base = this.buildConversationDetailBase(state, true);
    if (!base) {
      return;
    }
    this.postToView(state, "conversationDetail", base);

    if (!this.deps.session.isConnected()) {
      this.pushConversationDetailBase(state, false, {
        error: "当前离线，无法加载详情",
      });
      return;
    }

    try {
      if (base.kind === "group") {
        const [detailRaw, membersRaw] = await Promise.all([
          typeof this.deps.session.getGroupDetail === "function"
            ? this.deps.session.getGroupDetail(base.targetId)
            : Promise.resolve(null),
          typeof this.deps.session.listGroupMembers === "function"
            ? this.deps.session.listGroupMembers(base.targetId)
            : Promise.resolve([]),
        ]);
        if (
          this.deps.session.getEpoch() !== originEpoch ||
          state.binding !== originBinding ||
          state.conversationId !== convId
        ) {
          return;
        }
        const now = Date.now();
        const groupDetail: GroupDetailProjection | undefined = detailRaw
          ? {
              groupId: detailRaw.groupId,
              groupName: detailRaw.groupName || detailRaw.groupId,
              notification: detailRaw.notification || undefined,
              introduction: detailRaw.introduction || undefined,
              memberCount: Math.max(0, Math.floor(detailRaw.memberCount || 0)),
              myRoleLevel: Math.trunc(detailRaw.myRoleLevel || 1),
              ownerUserId: detailRaw.ownerUserId || undefined,
            }
          : undefined;
        const selfUserId = this.deps.session.getSnapshot().userId;
        const selfAvatar = this.deps.session.getAvatarDataUrl?.();
        const buildMembers = (): GroupMemberProjection[] =>
          membersRaw.map((m) => {
            const ref = m.avatarUrl?.trim();
            const cached = ref
              ? this.deps.session.getCachedAvatarRef?.(ref)
              : undefined;
            const avatarDataUrl =
              cached ?? (m.userId === selfUserId ? selfAvatar : undefined);
            return {
              userId: m.userId,
              displayName:
                m.groupNickname || m.displayName || m.userNickname || m.userId,
              roleLevel: Math.trunc(m.roleLevel || 1),
              muted: typeof m.muteEndTime === "number" && m.muteEndTime > now,
              ...(avatarDataUrl ? { avatarDataUrl } : {}),
            };
          });
        this.pushConversationDetailBase(state, false, {
          groupDetail,
          members: buildMembers(),
        });

        const resolveRef = this.deps.session.resolveAvatarRef;
        if (typeof resolveRef === "function") {
          const pendingRefs = Array.from(
            new Set(
              membersRaw
                .map((m) => m.avatarUrl?.trim() ?? "")
                .filter(
                  (ref) =>
                    ref.startsWith("media:") &&
                    !this.deps.session.getCachedAvatarRef?.(ref),
                ),
            ),
          ).slice(0, 40);
          if (pendingRefs.length > 0) {
            void Promise.allSettled(
              pendingRefs.map((ref) => resolveRef.call(this.deps.session, ref)),
            ).then((results) => {
              if (
                this.deps.session.getEpoch() !== originEpoch ||
                state.binding !== originBinding ||
                state.conversationId !== convId
              ) {
                return;
              }
              const anyResolved = results.some(
                (r) => r.status === "fulfilled" && Boolean(r.value),
              );
              if (anyResolved) {
                this.pushConversationDetailBase(state, false, {
                  groupDetail,
                  members: buildMembers(),
                });
              }
            });
          }
        }
      } else {
        const blacklist =
          typeof this.deps.session.listBlacklist === "function"
            ? await this.deps.session.listBlacklist()
            : [];
        if (
          this.deps.session.getEpoch() !== originEpoch ||
          state.binding !== originBinding ||
          state.conversationId !== convId
        ) {
          return;
        }
        const blocked = blacklist.includes(base.targetId);
        this.pushConversationDetailBase(state, false, { blocked });
      }
    } catch (err) {
      if (
        this.deps.session.getEpoch() !== originEpoch ||
        state.binding !== originBinding ||
        state.conversationId !== convId
      ) {
        return;
      }
      this.pushConversationDetailBase(state, false, {
        error: err instanceof Error ? err.message : "加载会话详情失败",
      });
    }
  }

  private pushError(
    state: ViewState,
    code: string,
    message: string,
    actions: HostErrorAction[],
    requestId?: string,
  ): void {
    this.postToView(state, "error", {
      requestId,
      code,
      message,
      actions,
    });
  }

  private draftKey(conversationId: string): string | null {
    const snap = this.deps.session.getSnapshot();
    if (!snap.endpoints || !snap.userId) {
      return null;
    }
    return `${snap.endpoints.apiBaseUrl}::${snap.endpoints.wsUrl}::${snap.userId}::${conversationId}`;
  }

  private getOrCreateDraft(conversationId: string): DraftEntry | null {
    const key = this.draftKey(conversationId);
    if (!key) return null;
    let entry = this.drafts.get(key);
    if (!entry) {
      entry = { version: 0, text: "" };
      this.drafts.set(key, entry);
    }
    return entry;
  }

  private isDraftEditableForView(viewKind: ViewKind, conversationId: string): boolean {
    const owner = this.draftOwnerByConv.get(conversationId);
    if (!owner) {
      return true;
    }
    return owner === viewKind;
  }

  private releaseDraftOwnership(viewKind: ViewKind): void {
    for (const [convId, owner] of this.draftOwnerByConv.entries()) {
      if (owner === viewKind) {
        this.draftOwnerByConv.delete(convId);
        // Notify any other view bound to the same conversation that it can now edit.
        for (const other of this.viewStates.values()) {
          if (other.viewKind !== viewKind && other.conversationId === convId) {
            this.pushDraftState(other, convId, false);
          }
        }
      }
    }
  }

  private pushDraftState(state: ViewState, conversationId: string, conflict: boolean): void {
    const entry = this.getOrCreateDraft(conversationId) ?? { version: 0, text: "" };
    const editable = this.isDraftEditableForView(state.viewKind, conversationId);
    this.postToView(state, "draftChanged", {
      conversationId,
      draftVersion: entry.version,
      text: entry.text,
      editable,
      conflict: conflict ? true : undefined,
    });
  }

  private hydrateChatView(state: ViewState): void {
    this.pushSessionStatus(state);
    if (state.viewKind === "sideChat") {
      this.pushConversations(state);
      this.pushRoster(state);
    }
    if (state.conversationId) {
      this.pushMessages(state);
      this.pushDraftState(state, state.conversationId, false);
      const preview =
        this.globalPreview &&
        this.globalPreview.targetConversationId === state.conversationId
          ? this.globalPreview
          : null;
      state.lastPreview = preview;
      this.postToView(state, "sharePreview", { preview });
    }
  }

  private async bindViewToConversation(
    state: ViewState,
    conversationId: string,
    title?: string,
  ): Promise<void> {
    if (this.activeReadViewKind === state.viewKind) {
      this.revokeReadQualification();
    }
    const prevConv = state.conversationId;
    if (prevConv && prevConv !== conversationId && this.draftOwnerByConv.get(prevConv) === state.viewKind) {
      this.draftOwnerByConv.delete(prevConv);
    }

    state.binding += 1;
    state.conversationId = conversationId;
    state.conversationTitle = title || conversationId;
    state.atBottom = false;
    state.renderedMaxSeq = 0;
    state.hasMore = true;
    state.reachedLocalLimit = false;
    state.loadingOlder = false;
    state.olderError = undefined;
    state.inFlightRequests.clear();

    if (state.viewKind === "chat" && this.chatPanel) {
      this.chatPanel.title = state.conversationTitle;
    }

    this.syncActiveConversationToSidebar();

    const originBinding = state.binding;
    const originEpoch = this.deps.session.getEpoch();

    this.pushMessages(state);
    this.pushDraftState(state, conversationId, false);
    const preview =
      this.globalPreview && this.globalPreview.targetConversationId === conversationId
        ? this.globalPreview
        : null;
    this.postToView(state, "sharePreview", { preview });

    try {
      await this.deps.session.openConversation(conversationId, title);
    } catch {
      this.log("openConversation.failed");
    }

    if (
      state.binding !== originBinding ||
      this.deps.session.getEpoch() !== originEpoch
    ) {
      return;
    }
    this.pushMessages(state);
    this.evaluateReadQualification();
  }

  private revokeReadQualification(): void {
    this.activeReadViewKind = null;
    this.deps.session.setActiveReadConversation("");
  }

  private evaluateReadQualification(): void {
    if (!this.windowFocused || !this.deps.session.isConnected()) {
      this.revokeReadQualification();
      return;
    }

    for (const kind of ["chat", "sideChat"] as const) {
      const state = this.viewStates.get(kind);
      if (
        !state ||
        !state.conversationId ||
        !state.visible ||
        !state.focused ||
        !state.atBottom ||
        state.renderedMaxSeq <= 0
      ) {
        continue;
      }
      if (this.activeReadViewKind && this.activeReadViewKind !== kind) {
        continue;
      }
      this.activeReadViewKind = kind;
      this.deps.session.setActiveReadConversation(state.conversationId);
      const localMax = maxPositiveSeq(this.deps.session.getMessages(state.conversationId));
      const targetSeq = Math.min(state.renderedMaxSeq, localMax || state.renderedMaxSeq);
      if (targetSeq > 0) {
        void this.deps.session.markReadUpTo(state.conversationId, targetSeq);
      }
      return;
    }

    this.revokeReadQualification();
  }

  private async handleIncomingMessage(viewKind: ViewKind, raw: unknown): Promise<void> {
    if (this.disposed) return;
    const state = this.viewStates.get(viewKind);
    if (!state) return;

    const parsed = parseWebviewToHostMessage(raw);
    if (!parsed.ok) {
      this.log(`protocol.invalid view=${viewKind}`);
      this.pushError(state, "INVALID_MESSAGE", parsed.reason, ["dismiss"]);
      return;
    }

    const msg: WebviewToHostMessage = parsed.value;
    const currentEpoch = this.deps.session.getEpoch();

    // `ready` bootstraps the view, so allow epoch 0 / binding 0.
    if (msg.type === "ready") {
      state.lastAvatarDataUrl = undefined;
      this.pushSessionStatus(state);
      if (viewKind === "settings") {
        await this.loadSettings(state);
      } else if (viewKind === "conversations") {
        this.pushConversations(state);
        this.pushRoster(state);
        this.pushAgentWorkbench(state);
      } else {
        this.hydrateChatView(state);
        this.pushAgentWorkbench(state);
      }
      return;
    }

    // Drop stale epoch or binding messages before touching SDK state.
    if (msg.epoch !== currentEpoch || msg.binding !== state.binding) {
      this.log(`protocol.stale view=${viewKind} type=${msg.type}`);
      return;
    }

    // Deduplicate concurrent (binding, requestId) submissions.
    const reqKey = `${msg.binding}:${msg.requestId}`;
    if (state.inFlightRequests.has(reqKey)) {
      return;
    }
    state.inFlightRequests.add(reqKey);

    try {
      await this.dispatchMessage(state, msg);
    } catch (err) {
      if (state.binding === msg.binding && currentEpoch === this.deps.session.getEpoch()) {
        const detail = err instanceof Error ? err.message : "操作失败，请重试";
        this.pushError(state, "ACTION_FAILED", detail, ["dismiss"], msg.requestId);
      }
    } finally {
      state.inFlightRequests.delete(reqKey);
    }
  }

  private async dispatchMessage(state: ViewState, msg: WebviewToHostMessage): Promise<void> {
    switch (msg.type) {
      case "open": {
        const conv = this.deps.session
          .getConversations()
          .find((c) => c.conversationId === msg.payload.conversationId);
        await this.openConversationInView(
          msg.payload.conversationId,
          state.viewKind === "sideChat" ? "sideChat" : "chat",
          conv?.title,
        );
        return;
      }

      case "openDirect": {
        if (!this.deps.session.isConnected()) {
          this.pushError(state, "OFFLINE", "当前未连接，无法发起单聊", ["signIn", "dismiss"], msg.requestId);
          return;
        }
        const conv = this.deps.session.ensureDirectConversation(
          msg.payload.targetUserId,
          msg.payload.title,
        );
        if (!conv) {
          this.pushError(state, "OPEN_DIRECT_FAILED", "无法打开单聊会话", ["dismiss"], msg.requestId);
          return;
        }
        await this.openConversationInView(
          conv.conversationId,
          state.viewKind === "sideChat" ? "sideChat" : "chat",
          conv.title,
        );
        return;
      }

      case "openGroup": {
        if (!this.deps.session.isConnected()) {
          this.pushError(state, "OFFLINE", "当前未连接，无法打开群聊", ["signIn", "dismiss"], msg.requestId);
          return;
        }
        const conv = this.deps.session.ensureGroupConversation(
          msg.payload.groupId,
          msg.payload.groupName || msg.payload.groupId,
        );
        if (!conv) {
          this.pushError(state, "OPEN_GROUP_FAILED", "无法打开群聊会话", ["dismiss"], msg.requestId);
          return;
        }
        await this.openConversationInView(
          conv.conversationId,
          state.viewKind === "sideChat" ? "sideChat" : "chat",
          conv.title,
        );
        return;
      }

      case "friendRequestAction": {
        if (!this.deps.session.isConnected()) {
          this.pushError(state, "OFFLINE", "当前离线，无法处理好友申请", ["retry", "dismiss"], msg.requestId);
          return;
        }
        try {
          const { action, friendUserId } = msg.payload;
          if (action === "accept") {
            await this.deps.session.acceptFriendRequest(friendUserId);
            void vscode.window.showInformationMessage(
              `CheeseIM: 已同意 ${friendUserId} 的好友申请。`,
            );
          } else if (action === "reject") {
            await this.deps.session.rejectFriendRequest(friendUserId);
            void vscode.window.showInformationMessage(
              `CheeseIM: 已拒绝 ${friendUserId} 的好友申请。`,
            );
          } else if (action === "cancel") {
            await this.deps.session.cancelFriendRequest(friendUserId);
            void vscode.window.showInformationMessage(
              `CheeseIM: 已撤回发给 ${friendUserId} 的好友申请。`,
            );
          }
          this.pushRoster(state);
        } catch (err) {
          const message = err instanceof Error ? err.message : "处理好友申请失败";
          this.pushError(state, "FRIEND_REQUEST_FAILED", message, ["dismiss"], msg.requestId);
        }
        return;
      }

      case "older": {
        if (!state.conversationId || state.loadingOlder) return;
        state.loadingOlder = true;
        state.olderError = undefined;
        this.pushMessages(state);
        try {
          const res = await this.deps.session.loadOlderMessages(state.conversationId);
          state.hasMore = res.hasMore;
          state.reachedLocalLimit = res.reachedLocalLimit;
        } catch {
          state.olderError = "加载历史消息失败，请稍后重试";
        } finally {
          state.loadingOlder = false;
          this.pushMessages(state);
        }
        return;
      }

      case "draft": {
        if (!state.conversationId) return;
        const convId = state.conversationId;
        const entry = this.getOrCreateDraft(convId);
        if (!entry) return;

        // Focus-locked draft (§1.3 & A2): only the owner view can mutate.
        const currentOwner = this.draftOwnerByConv.get(convId);
        if (currentOwner && currentOwner !== state.viewKind) {
          this.pushDraftState(state, convId, true);
          return;
        }
        if (msg.payload.draftVersion !== entry.version) {
          this.pushDraftState(state, convId, true);
          return;
        }
        this.draftOwnerByConv.set(convId, state.viewKind);
        entry.version += 1;
        entry.text = msg.payload.text;
        this.pushDraftState(state, convId, false);
        for (const other of this.viewStates.values()) {
          if (other.viewKind !== state.viewKind && other.conversationId === convId) {
            this.pushDraftState(other, convId, false);
          }
        }
        return;
      }

      case "copyText":
        await vscode.env.clipboard.writeText(msg.payload.text);
        return;
      case "revokeMessage":
        if (!state.conversationId || state.conversationId !== msg.payload.conversationId) return;
        await this.deps.session.revokeMessage?.(state.conversationId, msg.payload.serverMsgId);
        return;
      case "loadSettingsState":
        if (state.viewKind === "settings") await this.loadSettings(state);
        return;
      case "updateProfile": {
        if (state.viewKind !== "settings") return;
        const nickname = msg.payload.nickname?.trim();
        if (!nickname) throw new Error("昵称不能为空");
        await this.deps.session.updateMyProfile?.({ nickname });
        if (msg.epoch === this.deps.session.getEpoch()) await this.loadSettings(state, "昵称已保存");
        return;
      }
      case "updateSettings": {
        if (state.viewKind !== "settings") return;
        const config = vscode.workspace.getConfiguration("cheeseim");
        const { receiveOpt, sendKey, density } = msg.payload;
        if (receiveOpt !== undefined) await this.deps.session.updateUserSettings?.(receiveOpt);
        if (sendKey) await config.update("sendKey", sendKey, vscode.ConfigurationTarget.Global);
        if (density) await config.update("density", density, vscode.ConfigurationTarget.Global);
        if (msg.epoch === this.deps.session.getEpoch()) await this.loadSettings(state, "偏好已保存");
        return;
      }
      case "deviceAction": {
        if (state.viewKind !== "settings") return;
        const { action, deviceId } = msg.payload;
        if (action !== "refresh") {
          const all = action === "kickoffAll";
          if (!all && !this.settingsState?.devices.some(device => device.deviceId === deviceId)) {
            throw new Error("请刷新在线设备后重试");
          }
          const confirmed = await vscode.window.showWarningMessage(
            all ? "下线该账号的所有设备（包含本机）？" : `下线设备 ${deviceId}？`,
            { modal: true }, "确认下线",
          );
          if (confirmed !== "确认下线" || msg.epoch !== this.deps.session.getEpoch()) return;
          if (all) await this.deps.session.kickoffAllDevices?.();
          else await this.deps.session.kickoffDevice?.(deviceId!);
        }
        if (msg.epoch === this.deps.session.getEpoch()) await this.loadSettings(state);
        return;
      }

      case "sendText": {
        if (!state.conversationId) return;
        const convId = state.conversationId;
        const entry = this.getOrCreateDraft(convId);
        if (!entry) {
          this.pushError(state, "NOT_SIGNED_IN", "请先登录后再发送消息", ["signIn"], msg.requestId);
          return;
        }
        if (!this.deps.session.isConnected()) {
          this.pushError(state, "OFFLINE", "当前离线，无法发送消息", ["retry"], msg.requestId);
          return;
        }
        const currentOwner = this.draftOwnerByConv.get(convId);
        if (currentOwner && currentOwner !== state.viewKind) {
          this.pushDraftState(state, convId, true);
          return;
        }
        if (msg.payload.draftVersion !== entry.version) {
          this.pushDraftState(state, convId, true);
          return;
        }
        const textToSend = entry.text;
        if (!textToSend.trim()) {
          this.pushError(state, "EMPTY_MESSAGE", "消息内容不能为空", ["dismiss"], msg.requestId);
          return;
        }

        // Synchronously consume draft version BEFORE invoking sendText so duplicate sends never double-send.
        entry.version += 1;
        const consumedVersion = entry.version;
        entry.text = "";
        this.draftOwnerByConv.set(convId, state.viewKind);
        this.pushDraftState(state, convId, false);

        try {
          await this.deps.session.sendText(convId, textToSend, msg.payload.replyTo);
          // 个人 Agent Thread 免 @ 直接投递到本机 ACP 守护进程
          const thread = this.agentThreads.find((t) => t.conversationId === convId);
          if (thread && this.deps.agentDaemon) {
            const snap = this.deps.session.getSnapshot();
            void this.deps.agentDaemon
              .startTurn(convId, {
                prompt: textToSend,
                quotedText: msg.payload.replyTo?.preview,
                senderId: snap.userId ?? "",
                isOwner: true,
              })
              .catch((err) => {
                this.log(`agent.startTurn failed: ${err instanceof Error ? err.message : String(err)}`);
              });
          }
        } catch (err) {
          if (msg.epoch !== this.deps.session.getEpoch()) return;
          const stillBound = this.viewStates.get(state.viewKind) === state &&
            state.binding === msg.binding && state.conversationId === convId;
          if (entry.version === consumedVersion && entry.text === "") {
            entry.version += 1;
            entry.text = textToSend;
            for (const view of this.viewStates.values()) {
              if (view.conversationId === convId) this.pushDraftState(view, convId, false);
            }
          }
          if (!stillBound) return;
          const message = err instanceof Error ? err.message : "发送消息失败";
          this.pushError(state, "SEND_FAILED", message, ["retry", "dismiss"], msg.requestId);
        }
        return;
      }

      case "retry": {
        if (!state.conversationId) return;
        try {
          await this.deps.session.retryFailedMessage(
            state.conversationId,
            msg.payload.clientMsgId,
          );
        } catch (err) {
          const message = err instanceof Error ? err.message : "重试发送失败";
          this.pushError(state, "RETRY_FAILED", message, ["dismiss"], msg.requestId);
        }
        return;
      }

      case "focus": {
        state.focused = msg.payload.focused;
        if (state.conversationId) {
          if (msg.payload.focused) {
            this.draftOwnerByConv.set(state.conversationId, state.viewKind);
            if (this.activeReadViewKind && this.activeReadViewKind !== state.viewKind) {
              this.revokeReadQualification();
            }
          } else {
            if (this.draftOwnerByConv.get(state.conversationId) === state.viewKind) {
              this.draftOwnerByConv.delete(state.conversationId);
            }
            if (this.activeReadViewKind === state.viewKind) {
              this.revokeReadQualification();
            }
          }
          this.pushDraftState(state, state.conversationId, false);
          for (const other of this.viewStates.values()) {
            if (other.viewKind !== state.viewKind && other.conversationId === state.conversationId) {
              this.pushDraftState(other, state.conversationId, false);
            }
          }
        }
        this.evaluateReadQualification();
        return;
      }

      case "atBottom": {
        if (!state.conversationId) return;
        if (msg.payload.revision !== state.lastMessagesRevision) {
          // Stale scroll watermark; wait for latest snapshot ack.
          return;
        }
        state.atBottom = msg.payload.atBottom;
        state.renderedMaxSeq = msg.payload.renderedMaxSeq;
        if (!msg.payload.atBottom && this.activeReadViewKind === state.viewKind) {
          this.revokeReadQualification();
        } else {
          this.evaluateReadQualification();
        }
        return;
      }

      case "cancelPreview": {
        this.deps.share.cancelPreview(msg.payload.previewId);
        return;
      }

      case "logPreviewEdit": {
        this.deps.share.editLogPreview(msg.payload.previewId, msg.payload.editedText);
        return;
      }

      case "locate": {
        if (!state.conversationId) {
          this.pushError(state, "NO_CONVERSATION", "当前未绑定会话", ["dismiss"], msg.requestId);
          return;
        }
        const messages = this.deps.session.getMessages(state.conversationId);
        const found = messages.find((m) =>
          msg.payload.serverMsgId
            ? m.serverMsgId === msg.payload.serverMsgId
            : m.localId === msg.payload.localId,
        );
        if (!found) {
          this.pushError(state, "MESSAGE_NOT_FOUND", "未找到对应的消息记录", ["dismiss"], msg.requestId);
          return;
        }
        if (found.revoked) {
          this.pushError(state, "MESSAGE_REVOKED", "该消息已撤回，无法定位", ["dismiss"], msg.requestId);
          return;
        }
        await this.deps.git.locateFromMessage(found);
        return;
      }

      case "loadAttachmentMedia": {
        await this.handleLoadAttachmentMedia(
          state,
          msg.payload.localId,
          msg.payload.serverMsgId,
          msg.payload.variant ?? "original",
        );
        return;
      }

      case "downloadAttachment": {
        await this.handleDownloadAttachment(
          state,
          msg.payload.localId,
          msg.payload.serverMsgId,
          msg.requestId,
        );
        return;
      }

      case "uiAction": {
        await this.handleUiAction(msg.payload.action, state);
        return;
      }

      case "loadConversationDetail": {
        await this.loadAndPushConversationDetail(state);
        return;
      }

      case "updateConversationPref": {
        if (!state.conversationId) {
          this.pushError(state, "NO_CONVERSATION", "当前未绑定会话", ["dismiss"], msg.requestId);
          return;
        }
        if (typeof this.deps.session.updateConversationSettings !== "function") {
          this.pushError(state, "UNSUPPORTED", "当前版本不支持更新会话偏好", ["dismiss"], msg.requestId);
          return;
        }
        try {
          await this.deps.session.updateConversationSettings(state.conversationId, {
            pinned: msg.payload.pinned,
            recvMsgOpt: msg.payload.recvMsgOpt,
          });
          await this.loadAndPushConversationDetail(state);
        } catch (err) {
          const message = err instanceof Error ? err.message : "更新会话设置失败";
          this.pushError(state, "UPDATE_PREF_FAILED", message, ["dismiss"], msg.requestId);
        }
        return;
      }

      case "conversationAction": {
        await this.handleConversationAction(state, msg.payload.action, msg.requestId);
        return;
      }

      case "groupMemberAction": {
        await this.handleGroupMemberAction(
          state,
          msg.payload.action,
          msg.payload.userId,
          msg.requestId,
        );
        return;
      }

      case "openExternalLink": {
        const trustedDomains = this.readTrustedHostingDomains();
        const parsed =
          parseTrustedHostingLink(msg.payload.url, trustedDomains) ??
          parseTrustedHostingUrl(msg.payload.url, trustedDomains);
        if (!parsed) {
          this.pushError(
            state,
            "UNTRUSTED_LINK",
            "仅允许打开受信任托管域的白名单 HTTPS 链接",
            ["dismiss"],
            msg.requestId,
          );
          return;
        }
        const activeRepoKey = this.cachedProjectContext?.repoKey;
        const isCurrentRepo = Boolean(activeRepoKey && activeRepoKey === parsed.repoKey);
        const detail = isCurrentRepo
          ? `将打开当前项目链接：\n${parsed.url}`
          : `该链接不属于当前活动工作区仓库，请确认后打开：\n${parsed.url}`;
        const confirmLabel = "打开链接";
        const choice = await vscode.window.showInformationMessage(
          `打开外部链接 ${parsed.label} (${parsed.repoKey})？`,
          { modal: true, detail },
          confirmLabel,
        );
        if (choice !== confirmLabel) {
          return;
        }
        await vscode.env.openExternal(vscode.Uri.parse(parsed.url));
        return;
      }

      case "openFileLink": {
        await this.handleOpenFileLink(
          state,
          msg.payload.path,
          msg.payload.line,
          msg.payload.endLine,
          msg.requestId,
        );
        return;
      }

      case "reviewAgentChanges": {
        await this.handleReviewAgentChanges(
          state,
          msg.payload.paths,
          msg.requestId,
        );
        return;
      }

      case "updateAgentThread": {
        if (!this.deps.agentDaemon) {
          this.pushError(state, "AGENT_DAEMON_UNAVAILABLE", "本机 ACP 守护进程未启用", ["dismiss"], msg.requestId);
          return;
        }
        try {
          await this.deps.agentDaemon.updateThread(msg.payload.conversationId, {
            activeAgentId: msg.payload.activeAgentId,
            permissionMode: msg.payload.permissionMode,
            useWorktree: msg.payload.useWorktree,
          });
          await this.syncAgentWorkbench();
        } catch (err) {
          this.pushError(
            state,
            "AGENT_THREAD_UPDATE_FAILED",
            `更新 Agent Thread 失败：${err instanceof Error ? err.message : String(err)}`,
            ["dismiss"],
            msg.requestId,
          );
        }
        return;
      }

      case "resetAgentThread": {
        if (!this.deps.agentDaemon) {
          this.pushError(state, "AGENT_DAEMON_UNAVAILABLE", "本机 ACP 守护进程未启用", ["dismiss"], msg.requestId);
          return;
        }
        try {
          await this.deps.agentDaemon.resetThread(msg.payload.conversationId);
          for (const [taskId, turn] of this.liveAgentTurns.entries()) {
            if (turn.conversationId === msg.payload.conversationId) {
              this.liveAgentTurns.delete(taskId);
            }
          }
          this.broadcastAgentWorkbench();
        } catch (err) {
          this.pushError(
            state,
            "AGENT_THREAD_RESET_FAILED",
            `重置上下文失败：${err instanceof Error ? err.message : String(err)}`,
            ["dismiss"],
            msg.requestId,
          );
        }
        return;
      }

      case "resolveAgentPermission": {
        if (!this.deps.agentDaemon) {
          this.pushError(state, "AGENT_DAEMON_UNAVAILABLE", "本机 ACP 守护进程未启用", ["dismiss"], msg.requestId);
          return;
        }
        const actorUserId = this.deps.session.getSnapshot().userId ?? "";
        try {
          await this.deps.agentDaemon.resolvePermission(
            msg.payload.nonce,
            msg.payload.decision,
            actorUserId,
          );
          for (const turn of this.liveAgentTurns.values()) {
            if (turn.pendingPermission?.nonce === msg.payload.nonce) {
              turn.pendingPermission = undefined;
              turn.status = msg.payload.decision === "deny" ? "cancelled" : "running";
            }
          }
          this.broadcastAgentWorkbench();
        } catch (err) {
          this.pushError(
            state,
            "AGENT_PERM_FAILED",
            `审批操作失败：${err instanceof Error ? err.message : String(err)}`,
            ["dismiss"],
            msg.requestId,
          );
        }
        return;
      }

      case "threadWorktreeAction": {
        if (!this.deps.agentDaemon) {
          this.pushError(state, "AGENT_DAEMON_UNAVAILABLE", "本机 ACP 守护进程未启用", ["dismiss"], msg.requestId);
          return;
        }
        const { conversationId, action, message, force } = msg.payload;
        try {
          if (action === "diff") {
            const diff = await this.deps.agentDaemon.getThreadDiff(conversationId);
            const doc = await vscode.workspace.openTextDocument({
              language: "diff",
              content: diff.patch || "# 当前 Worktree 无未提交变更\n",
            });
            await vscode.window.showTextDocument(doc, { preview: true });
          } else if (action === "commit") {
            const commitMsg =
              message?.trim() ||
              (await vscode.window.showInputBox({
                title: "CheeseIM: 提交 Agent Worktree 变更",
                prompt: "输入提交信息",
                value: "chore: apply agent changes",
                ignoreFocusOut: true,
              }))?.trim();
            if (!commitMsg) return;
            await this.deps.agentDaemon.commitThreadWorktree(conversationId, commitMsg);
            void vscode.window.showInformationMessage("CheeseIM: Worktree 变更已提交。");
            await this.syncAgentWorkbench();
          } else if (action === "merge") {
            await this.deps.agentDaemon.mergeThreadWorktree(conversationId);
            void vscode.window.showInformationMessage("CheeseIM: Worktree 分支已合并至主工作区。");
            await this.syncAgentWorkbench();
          } else if (action === "cleanup") {
            await this.deps.agentDaemon.cleanupThreadWorktree(conversationId, Boolean(force));
            void vscode.window.showInformationMessage("CheeseIM: Worktree 已清理。");
            await this.syncAgentWorkbench();
          }
        } catch (err) {
          this.pushError(
            state,
            "WORKTREE_ACTION_FAILED",
            `Worktree 操作失败：${err instanceof Error ? err.message : String(err)}`,
            ["dismiss"],
            msg.requestId,
          );
        }
        return;
      }

      case "manageTrustedBot": {
        const botId = msg.payload.botUserId.trim();
        if (!botId) {
          this.pushError(state, "INVALID_BOT_ID", "Bot 用户 ID 不能为空", ["dismiss"], msg.requestId);
          return;
        }
        await updateTrustedBotUserId(
          msg.payload.action,
          botId,
          this.deps.globalState,
        );
        for (const viewState of this.viewStates.values()) {
          this.pushSessionStatus(viewState);
        }
        return;
      }

      case "agentCommand": {
        if (!state.conversationId) {
          this.pushError(state, "NO_CONVERSATION", "当前未绑定会话", ["dismiss"], msg.requestId);
          return;
        }
        const cmd = msg.payload.command.trim();
        if (!/^\/agent [a-zA-Z0-9 _./:-]{1,192}$/.test(cmd)) {
          this.pushError(state, "INVALID_AGENT_CMD", "Agent 控制指令格式非法", ["dismiss"], msg.requestId);
          return;
        }
        try {
          const replyTo = msg.payload.replyToMsgId
            ? { serverMsgId: msg.payload.replyToMsgId, preview: "Agent 卡片" }
            : undefined;
          await this.deps.session.sendText(state.conversationId, cmd, replyTo);
        } catch (err) {
          this.pushError(
            state,
            "SEND_FAILED",
            `发送 Agent 控制指令失败：${err instanceof Error ? err.message : String(err)}`,
            ["dismiss"],
            msg.requestId,
          );
        }
        return;
      }
    }
  }

  private async handleOpenFileLink(
    state: ViewState,
    rawPath: string,
    line: number | undefined,
    endLine: number | undefined,
    requestId: string,
  ): Promise<void> {
    const folders = vscode.workspace.workspaceFolders;
    if (!folders || folders.length === 0) {
      this.pushError(state, "NO_WORKSPACE", "当前未打开任何工作区目录，无法跳转文件", ["dismiss"], requestId);
      return;
    }

    let cleaned = rawPath.trim();
    if (cleaned.startsWith("file://")) {
      try {
        cleaned = vscode.Uri.parse(cleaned).fsPath;
      } catch {
        cleaned = cleaned.replace(/^file:\/\//i, "");
      }
    }
    try {
      cleaned = decodeURIComponent(cleaned);
    } catch {
      // keep raw when percent-encoding is invalid
    }

    const candidates: string[] = [];
    if (path.isAbsolute(cleaned)) {
      candidates.push(cleaned);
    } else {
      for (const folder of folders) {
        if (folder.uri.scheme === "file") {
          candidates.push(path.join(folder.uri.fsPath, cleaned));
        }
      }
    }

    let resolvedPath: string | null = null;
    let isDirectory = false;
    for (const candidate of candidates) {
      let realTarget: string;
      let stat: import("node:fs").Stats;
      try {
        realTarget = await fs.realpath(candidate);
        stat = await fs.stat(realTarget);
      } catch {
        continue;
      }
      let insideWorkspace = false;
      for (const folder of folders) {
        if (folder.uri.scheme !== "file") continue;
        let realRoot: string;
        try {
          realRoot = await fs.realpath(folder.uri.fsPath);
        } catch {
          continue;
        }
        const rel = path.relative(realRoot, realTarget);
        if (rel === "" || (!rel.startsWith("..") && !path.isAbsolute(rel))) {
          insideWorkspace = true;
          break;
        }
      }
      if (!insideWorkspace) {
        this.pushError(
          state,
          "FILE_OUT_OF_WORKSPACE",
          "已阻止打开工作区外部的文件路径",
          ["dismiss"],
          requestId,
        );
        return;
      }
      resolvedPath = realTarget;
      isDirectory = stat.isDirectory();
      break;
    }

    if (!resolvedPath) {
      this.pushError(
        state,
        "FILE_NOT_FOUND",
        `未在当前工作区找到目标路径：${rawPath}`,
        ["dismiss"],
        requestId,
      );
      return;
    }

    const uri = vscode.Uri.file(resolvedPath);
    if (isDirectory) {
      await vscode.commands.executeCommand("revealInExplorer", uri);
      return;
    }

    const doc = await vscode.workspace.openTextDocument(uri);
    const startLine0 = Math.max(0, (line ?? 1) - 1);
    const endLine0 = Math.max(startLine0, (endLine ?? line ?? 1) - 1);
    const selection = new vscode.Range(startLine0, 0, endLine0, 0);
    await vscode.window.showTextDocument(doc, { preview: true, selection });
  }

  private async handleReviewAgentChanges(
    state: ViewState,
    rawPaths: string[],
    requestId: string,
  ): Promise<void> {
    const folders = vscode.workspace.workspaceFolders;
    if (!folders || folders.length === 0) {
      this.pushError(state, "NO_WORKSPACE", "当前未打开工作区目录，无法打开 Diff 视图", ["dismiss"], requestId);
      return;
    }

    const resources: Array<{
      relPath: string;
      rightUri: vscode.Uri;
      leftUri: vscode.Uri;
    }> = [];

    for (const rawPath of rawPaths.slice(0, 32)) {
      let cleaned = rawPath.trim();
      if (cleaned.startsWith("file://")) {
        try {
          cleaned = vscode.Uri.parse(cleaned).fsPath;
        } catch {
          cleaned = cleaned.replace(/^file:\/\//i, "");
        }
      }
      let matchedRoot: string | null = null;
      let resolvedAbs: string | null = null;
      const candidates = path.isAbsolute(cleaned)
        ? [cleaned]
        : folders
            .filter((f) => f.uri.scheme === "file")
            .map((f) => path.join(f.uri.fsPath, cleaned));

      for (const candidate of candidates) {
        let realTarget: string;
        try {
          realTarget = await fs.realpath(candidate);
        } catch {
          continue;
        }
        for (const folder of folders) {
          if (folder.uri.scheme !== "file") continue;
          let realRoot: string;
          try {
            realRoot = await fs.realpath(folder.uri.fsPath);
          } catch {
            continue;
          }
          const rel = path.relative(realRoot, realTarget);
          if (rel === "" || (!rel.startsWith("..") && !path.isAbsolute(rel))) {
            matchedRoot = realRoot;
            resolvedAbs = realTarget;
            break;
          }
        }
        if (resolvedAbs) break;
      }

      if (!resolvedAbs || !matchedRoot) {
        continue;
      }
      const relPosix = path.relative(matchedRoot, resolvedAbs).split(path.sep).join("/");
      const leftContent = await new Promise<string>((resolve) => {
        import("node:child_process").then(({ execFile }) => {
          execFile(
            "git",
            ["-c", "core.quotePath=false", "show", `HEAD:${relPosix}`],
            { cwd: matchedRoot!, encoding: "utf8", maxBuffer: 4 * 1024 * 1024 },
            (err, stdout) => {
              resolve(err ? "" : stdout);
            },
          );
        });
      });

      const leftUri = vscode.Uri.from({
        scheme: "cheeseim-readonly",
        path: `/${relPosix}`,
        query: `id=${encodeURIComponent(crypto.randomUUID())}`,
      });
      // Fallback: if git provider has a readonly store, register directly; otherwise use untitled/file diff cleanly.
      const rightUri = vscode.Uri.file(resolvedAbs);
      resources.push({
        relPath: relPosix,
        rightUri,
        leftUri: leftContent
          ? (vscode.Uri.from({
              scheme: "untitled",
              path: `HEAD/${relPosix}`,
            }))
          : leftUri,
      });
    }

    if (resources.length === 0) {
      this.pushError(state, "NO_VALID_FILES", "未在当前工作区找到可对比的改动文件", ["dismiss"], requestId);
      return;
    }

    if (resources.length === 1) {
      const r = resources[0];
      await vscode.commands.executeCommand(
        "vscode.diff",
        r.leftUri,
        r.rightUri,
        `${path.basename(r.relPath)} (HEAD ↔ 工作区)`,
      );
      return;
    }

    try {
      await vscode.commands.executeCommand(
        "vscode.changes",
        `Agent Changes (${resources.length} files)`,
        resources.map((r) => [r.rightUri, r.leftUri, r.rightUri]),
      );
    } catch {
      const r = resources[0];
      await vscode.commands.executeCommand(
        "vscode.diff",
        r.leftUri,
        r.rightUri,
        `${path.basename(r.relPath)} (HEAD ↔ 工作区)`,
      );
    }
  }

  private async handleConversationAction(
    state: ViewState,
    action: ConversationActionKind,
    requestId: string,
  ): Promise<void> {
    if (!state.conversationId) {
      this.pushError(state, "NO_CONVERSATION", "当前未绑定会话", ["dismiss"], requestId);
      return;
    }
    const convId = state.conversationId;
    const conv = this.deps.session
      .getConversations()
      .find((c) => c.conversationId === convId);
    const kind: "direct" | "group" =
      conv?.kind === "group" || convId.startsWith("g:") ? "group" : "direct";
    const targetId = conv?.targetId ?? convId.slice(2);

    try {
      switch (action) {
        case "blockPeer": {
          if (kind !== "direct") return;
          if (typeof this.deps.session.blockUser !== "function") return;
          await this.deps.session.blockUser(targetId);
          void vscode.window.showInformationMessage(`CheeseIM: 已将 ${targetId} 加入黑名单`);
          await this.loadAndPushConversationDetail(state);
          return;
        }
        case "unblockPeer": {
          if (kind !== "direct") return;
          if (typeof this.deps.session.unblockUser !== "function") return;
          await this.deps.session.unblockUser(targetId);
          void vscode.window.showInformationMessage(`CheeseIM: 已将 ${targetId} 移出黑名单`);
          await this.loadAndPushConversationDetail(state);
          return;
        }
        case "deleteConversation": {
          if (typeof this.deps.session.deleteConversation !== "function") return;
          await this.deps.session.deleteConversation(convId);
          void vscode.window.showInformationMessage("CheeseIM: 已删除会话");
          state.conversationId = null;
          state.conversationTitle = "";
          if (this.conversationsView) {
            const listState = this.viewStates.get("conversations");
            if (listState) {
              this.pushConversations(listState);
            }
          }
          return;
        }
        case "leaveGroup": {
          if (kind !== "group") return;
          if (typeof this.deps.session.leaveGroup !== "function") return;
          await this.deps.session.leaveGroup(targetId);
          void vscode.window.showInformationMessage("CheeseIM: 已退出群聊");
          state.conversationId = null;
          state.conversationTitle = "";
          this.syncActiveConversationToSidebar();
          return;
        }
        case "dismissGroup": {
          if (kind !== "group") return;
          if (typeof this.deps.session.dismissGroup !== "function") return;
          await this.deps.session.dismissGroup(targetId);
          void vscode.window.showInformationMessage("CheeseIM: 已解散群聊");
          await this.loadAndPushConversationDetail(state);
          return;
        }
        case "inviteGroupMembers": {
          if (kind !== "group") return;
          if (typeof this.deps.session.inviteGroupMembers !== "function") return;
          const raw = await vscode.window.showInputBox({
            title: "CheeseIM: 邀请群成员",
            prompt: "输入要邀请的用户 ID，多个用英文逗号分隔",
            placeHolder: "例如 user-1, user-2",
            ignoreFocusOut: true,
          });
          if (!raw) return;
          const userIds: string[] = Array.from(
            new Set(
              raw
                .split(/[,，\s]+/)
                .map((s: string) => s.trim())
                .filter(Boolean),
            ),
          );
          if (userIds.length === 0) return;
          await this.deps.session.inviteGroupMembers(targetId, userIds);
          void vscode.window.showInformationMessage(
            `CheeseIM: 已邀请 ${userIds.length} 名成员`,
          );
          await this.loadAndPushConversationDetail(state);
          return;
        }
        case "attachLocalAgent": {
          if (kind !== "group" || !this.deps.onSetupLocalAgent) return;
          await this.deps.onSetupLocalAgent(targetId);
          for (const viewState of this.viewStates.values()) {
            this.pushSessionStatus(viewState);
          }
          await this.loadAndPushConversationDetail(state);
          return;
        }
        case "editGroupNotice": {
          if (kind !== "group") return;
          if (typeof this.deps.session.updateGroupInfo !== "function") return;
          const notice = await vscode.window.showInputBox({
            title: "CheeseIM: 编辑群公告",
            prompt: "输入新的群公告内容",
            ignoreFocusOut: true,
          });
          if (notice === undefined) return;
          await this.deps.session.updateGroupInfo(targetId, {
            notification: notice.trim(),
          });
          void vscode.window.showInformationMessage("CheeseIM: 群公告已更新");
          await this.loadAndPushConversationDetail(state);
          return;
        }
        case "editMyGroupNick": {
          if (kind !== "group") return;
          if (typeof this.deps.session.updateMyGroupNickname !== "function") return;
          const nick = await vscode.window.showInputBox({
            title: "CheeseIM: 修改我的群昵称",
            prompt: "输入你在当前群内的显示昵称",
            ignoreFocusOut: true,
          });
          if (nick === undefined) return;
          await this.deps.session.updateMyGroupNickname(targetId, nick.trim());
          void vscode.window.showInformationMessage("CheeseIM: 群昵称已更新");
          await this.loadAndPushConversationDetail(state);
          return;
        }
        case "toggleProjectBind": {
          if (kind !== "group") return;
          if (!vscode.workspace.isTrusted) {
            this.pushError(state, "UNTRUSTED_WORKSPACE", "未受信任工作区已禁用项目群绑定", ["dismiss"], requestId);
            return;
          }
          if (typeof this.deps.projects.toggleGroupBinding !== "function") return;
          const bound = await this.deps.projects.toggleGroupBinding(targetId);
          void vscode.window.showInformationMessage(
            bound ? "CheeseIM: 已关联到当前项目" : "CheeseIM: 已取消与当前项目的关联",
          );
          await this.refreshProjectContextAndPushList();
          await this.loadAndPushConversationDetail(state);
          return;
        }
        case "toggleDefaultProject": {
          if (kind !== "group") return;
          if (!vscode.workspace.isTrusted) {
            this.pushError(state, "UNTRUSTED_WORKSPACE", "未受信任工作区已禁用项目群绑定", ["dismiss"], requestId);
            return;
          }
          if (typeof this.deps.projects.toggleDefaultGroup !== "function") return;
          const isDefault = await this.deps.projects.toggleDefaultGroup(targetId);
          void vscode.window.showInformationMessage(
            isDefault ? "CheeseIM: 已设为当前项目默认群" : "CheeseIM: 已取消默认项目群",
          );
          await this.refreshProjectContextAndPushList();
          await this.loadAndPushConversationDetail(state);
          return;
        }
      }
    } catch (err) {
      const message = err instanceof Error ? err.message : "执行会话操作失败";
      this.pushError(state, "CONVERSATION_ACTION_FAILED", message, ["dismiss"], requestId);
    }
  }

  private async handleGroupMemberAction(
    state: ViewState,
    action: GroupMemberActionKind,
    userId: string,
    requestId: string,
  ): Promise<void> {
    if (!state.conversationId || !state.conversationId.startsWith("g:")) {
      this.pushError(state, "INVALID_CONVERSATION", "仅群聊支持成员管理", ["dismiss"], requestId);
      return;
    }
    const groupId = state.conversationId.slice(2);
    try {
      switch (action) {
        case "setAdmin":
          if (typeof this.deps.session.updateGroupMemberRole !== "function") return;
          await this.deps.session.updateGroupMemberRole(groupId, userId, 3);
          break;
        case "unsetAdmin":
          if (typeof this.deps.session.updateGroupMemberRole !== "function") return;
          await this.deps.session.updateGroupMemberRole(groupId, userId, 1);
          break;
        case "mute":
          if (typeof this.deps.session.muteGroupMember !== "function") return;
          await this.deps.session.muteGroupMember(groupId, userId, 3600);
          break;
        case "unmute":
          if (typeof this.deps.session.muteGroupMember !== "function") return;
          await this.deps.session.muteGroupMember(groupId, userId, 0);
          break;
        case "kick":
          if (typeof this.deps.session.removeGroupMembers !== "function") return;
          await this.deps.session.removeGroupMembers(groupId, [userId]);
          break;
        case "rename": {
          let currentName = userId;
          if (typeof this.deps.session.listGroupMembers === "function") {
            const members = await this.deps.session.listGroupMembers(groupId).catch(() => []);
            const target = members.find((m) => m.userId === userId);
            if (target) {
              currentName =
                target.groupNickname || target.displayName || target.userNickname || userId;
            }
          }
          const rawInput = await vscode.window.showInputBox({
            title: "重命名 Bot / Agent",
            prompt: "输入新的展示名称（个人托管 Agent 将同步更新全局名称与 @提及名）",
            value: currentName,
            validateInput: (val) => {
              const trimmed = val.trim();
              if (!trimmed) return "名称不能为空";
              if (trimmed.length > 64) return "名称不能超过 64 个字符";
              return undefined;
            },
          });
          if (rawInput === undefined) {
            return;
          }
          const nextName = rawInput.trim();
          let updatedGlobally = false;
          if (typeof this.deps.session.updateMyBot === "function") {
            try {
              await this.deps.session.updateMyBot(userId, { displayName: nextName });
              updatedGlobally = true;
              if (typeof this.deps.session.updateGroupMemberNickname === "function") {
                await this.deps.session
                  .updateGroupMemberNickname(groupId, userId, "")
                  .catch(() => {});
              }
            } catch {
              updatedGlobally = false;
            }
          }
          if (!updatedGlobally) {
            if (typeof this.deps.session.updateGroupMemberNickname !== "function") {
              throw new Error("当前服务端或客户端不支持修改群成员名称");
            }
            await this.deps.session.updateGroupMemberNickname(groupId, userId, nextName);
          }
          if (typeof this.deps.onRenameBot === "function") {
            await this.deps.onRenameBot(userId, nextName).catch(() => {});
          }
          void vscode.window.showInformationMessage(`CheeseIM: 已重命名为「${nextName}」`);
          break;
        }
        case "deleteBot": {
          if (typeof this.deps.session.deleteMyBot !== "function") {
            throw new Error("当前服务端或客户端不支持删除 Bot");
          }
          let displayName = userId;
          if (typeof this.deps.session.listGroupMembers === "function") {
            const members = await this.deps.session.listGroupMembers(groupId).catch(() => []);
            const target = members.find((m) => m.userId === userId);
            if (target) {
              displayName =
                target.groupNickname || target.displayName || target.userNickname || userId;
            }
          }
          const confirm = await vscode.window.showWarningMessage(
            `永久删除 Agent / Bot「${displayName}」？`,
            {
              modal: true,
              detail: "删除后将永久吊销该账号凭证、踢下线旧连接，并清理本机配置与钥匙串密钥。",
            },
            "永久删除",
          );
          if (confirm !== "永久删除") {
            return;
          }
          await this.deps.session.deleteMyBot(userId);
          if (typeof this.deps.session.removeGroupMembers === "function") {
            await this.deps.session.removeGroupMembers(groupId, [userId]).catch(() => {});
          }
          await updateTrustedBotUserId("remove", userId, this.deps.globalState).catch(() => {});
          if (typeof this.deps.onDeleteBot === "function") {
            await this.deps.onDeleteBot(userId).catch(() => {});
          }
          for (const viewState of this.viewStates.values()) {
            this.pushSessionStatus(viewState);
          }
          void vscode.window.showInformationMessage(`CheeseIM: 已永久删除「${displayName}」`);
          break;
        }
      }
      await this.loadAndPushConversationDetail(state);
    } catch (err) {
      const message = err instanceof Error ? err.message : "成员操作失败";
      this.pushError(state, "GROUP_MEMBER_ACTION_FAILED", message, ["dismiss"], requestId);
    }
  }

  private async handleUiAction(
    action: WebviewToHostMessage extends infer M
      ? M extends { type: "uiAction"; payload: { action: infer A } }
        ? A
        : never
      : never,
    state: ViewState,
  ): Promise<void> {
    switch (action) {
      case "signIn":
        await this.deps.session.signInInteractive();
        return;
      case "signOut":
        await this.deps.session.signOutInteractive();
        return;
      case "openSettings":
      case "openSettingsPanel":
        this.openSettingsPanel();
        return;
      case "reconnect": {
        const engine = this.deps.session.getEngine();
        if (engine) engine.reconnect();
        else await this.deps.session.signInInteractive();
        return;
      }
      case "changeAvatar": {
        if (state.viewKind !== "settings") return;
        const epoch = this.deps.session.getEpoch();
        const selected = await vscode.window.showOpenDialog({
          canSelectMany: false, canSelectFolders: false, canSelectFiles: true,
          filters: { "头像图片": ["png", "jpg", "jpeg", "gif", "webp"] },
        });
        if (!selected?.length || epoch !== this.deps.session.getEpoch()) return;
        const file = await this.deps.session.uploadAvatarFile?.(selected[0].fsPath);
        if (!file || epoch !== this.deps.session.getEpoch()) return;
        await this.deps.session.updateMyProfile?.({ avatarUrl: file.avatarUrl });
        if (epoch === this.deps.session.getEpoch()) await this.loadSettings(state, "头像已保存");
        return;
      }
      case "openVscodeSettings":
        await vscode.commands.executeCommand("workbench.action.openSettings", "cheeseim");
        return;
      case "manageProjectGroups":
        await this.deps.onManageProjectGroups();
        return;
      case "openSideChat":
        await this.openSideChatCommand();
        return;
      case "refreshConversations":
        await this.deps.session.ensureStarted();
        if (typeof this.deps.session.refreshRoster === "function") {
          await this.deps.session.refreshRoster().catch(() => {});
        }
        this.pushSessionStatus(state);
        this.pushConversations(state);
        this.pushRoster(state);
        return;
      case "refreshRoster":
        await this.deps.session.ensureStarted();
        if (typeof this.deps.session.refreshRoster === "function") {
          await this.deps.session.refreshRoster().catch(() => {});
        }
        this.pushRoster(state);
        return;
      case "addFriend":
        await this.deps.session.addFriendInteractive();
        return;
      case "createGroup":
        await this.createGroupCommand();
        return;
      case "createAgentThread":
        await this.createAgentThreadCommand(state);
        return;
      case "sendAttachment":
        await this.handleSendAttachment(state);
        return;
      case "shareCommit":
        await this.deps.onShareCommit(state.conversationId ?? undefined);
        return;
      case "shareDiff":
        if (this.deps.onShareDiff) {
          await this.deps.onShareDiff(state.conversationId ?? undefined);
        } else if (typeof this.deps.share.shareDiffHunkCommand === "function") {
          await this.deps.share.shareDiffHunkCommand(state.conversationId ?? undefined);
        }
        return;
      case "shareLog":
        await this.deps.onShareLog(state.conversationId ?? undefined);
        return;
      case "clearFilters":
        return;
    }
  }

  private async createAgentThreadCommand(state: ViewState): Promise<void> {
    if (!this.deps.session.isConnected()) {
      void vscode.window.showWarningMessage("CheeseIM: 请先登录并连接服务端后再新建 Agent Thread。");
      return;
    }
    if (!this.deps.agentDaemon) {
      if (this.deps.onSetupLocalAgent) {
        await this.deps.onSetupLocalAgent();
      } else {
        void vscode.window.showWarningMessage("CheeseIM: 本机 ACP 守护进程未启用。");
      }
      return;
    }
    const repoRoot = vscode.workspace.workspaceFolders?.[0]?.uri.fsPath;
    if (!repoRoot) {
      void vscode.window.showWarningMessage("CheeseIM: 请先打开一个工作区目录后再新建 Agent Thread。");
      return;
    }

    let engines: Array<{ id: string; label: string; present: boolean; installHint?: string }> = [];
    try {
      engines = await this.deps.agentDaemon.detectEngines();
    } catch (err) {
      void vscode.window.showWarningMessage(
        `CheeseIM: 无法连接本机 ACP 守护进程（${err instanceof Error ? err.message : String(err)}）。`,
      );
      return;
    }

    const fallbackEngines: Array<{
      id: string;
      label: string;
      present: boolean;
      installHint?: string;
    }> = [
      { id: "agy", label: "Antigravity (agy)", present: true },
      { id: "opencode", label: "OpenCode", present: true },
      { id: "claude-code-acp", label: "Claude Code (ACP)", present: true },
      { id: "codex-acp", label: "Codex (ACP)", present: true },
    ];
    const candidates = engines.length > 0 ? engines : fallbackEngines;

    const enginePick = await vscode.window.showQuickPick(
      candidates.map((e) => ({
        label: `${e.present ? "$(sparkle)" : "$(cloud-download)"} ${e.label}`,
        description: e.present ? "已就绪" : "未安装",
        detail: e.present ? e.id : e.installHint || "请先安装对应 ACP adapter",
        engineId: e.id,
        present: e.present,
        installHint: e.installHint,
      })),
      {
        title: "CheeseIM: 新建 Agent Thread（1/4 选择引擎）",
        placeHolder: "选择要绑定的本机 ACP 引擎",
        ignoreFocusOut: true,
      },
    );
    if (!enginePick) return;
    if (!enginePick.present) {
      if (enginePick.installHint) {
        await vscode.env.clipboard.writeText(enginePick.installHint);
        void vscode.window.showInformationMessage(
          `CheeseIM: 该引擎尚未安装，已复制安装命令：${enginePick.installHint}`,
        );
      } else {
        void vscode.window.showWarningMessage("CheeseIM: 该 ACP 引擎尚未安装。");
      }
      return;
    }

    const title = (
      await vscode.window.showInputBox({
        title: "CheeseIM: 新建 Agent Thread（2/4 Thread 标题）",
        value: `Agent · ${path.basename(repoRoot)}`,
        prompt: "输入个人 Agent Thread 名称",
        ignoreFocusOut: true,
      })
    )?.trim();
    if (!title) return;

    const wtPick = await vscode.window.showQuickPick<
      vscode.QuickPickItem & { useWorktree: boolean }
    >(
      [
        {
          label: "$(folder) 当前工作区",
          description: "直接在当前目录协作",
          detail: repoRoot,
          useWorktree: false,
        },
        {
          label: "$(git-branch) 独立 Git Worktree",
          description: "隔离分支与改动，支持 Review / 提交 / 合并 / 清理",
          detail: "适合并行任务与高风险重构",
          useWorktree: true,
        },
      ],
      {
        title: "CheeseIM: 新建 Agent Thread（3/4 工作目录模式）",
        placeHolder: "选择使用当前目录或隔离 Git Worktree",
        ignoreFocusOut: true,
      },
    );
    if (!wtPick) return;

    const permPick = await vscode.window.showQuickPick<
      vscode.QuickPickItem & { mode: "plan" | "ask" | "auto" }
    >(
      [
        {
          label: "$(shield) Ask 审批（推荐）",
          description: "写入与命令需内联审批（支持允许一次 / 本会话始终允许 / 拒绝）",
          mode: "ask",
        },
        {
          label: "$(eye) Plan 只读",
          description: "仅分析与规划，禁止写入或执行命令",
          mode: "plan",
        },
        {
          label: "$(zap) Auto 自动",
          description: "仅限本人私有 Thread 自动放行",
          mode: "auto",
        },
      ],
      {
        title: "CheeseIM: 新建 Agent Thread（4/4 权限档位）",
        placeHolder: "选择默认权限策略",
        ignoreFocusOut: true,
      },
    );
    if (!permPick) return;

    try {
      const group = await this.deps.session.createGroup(title, []);
      const groupId = group.groupId;
      const conversationId = `g:${groupId}`;
      if (typeof this.deps.session.updateGroupInfo === "function") {
        await this.deps.session
          .updateGroupInfo(groupId, { introduction: "[CheeseIM Agent Thread]" })
          .catch(() => {});
      }
      await this.deps.agentDaemon.createThread({
        conversationId,
        title,
        repoRoot,
        activeAgentId: enginePick.engineId,
        useWorktree: wtPick.useWorktree,
        permissionMode: permPick.mode,
      });
      await this.syncAgentWorkbench();
      await this.openConversationInView(conversationId, "chat", title);
    } catch (err) {
      this.pushError(
        state,
        "CREATE_AGENT_THREAD_FAILED",
        `新建 Agent Thread 失败：${err instanceof Error ? err.message : String(err)}`,
        ["dismiss"],
      );
    }
  }

  private findMessageForAttachment(
    state: ViewState,
    localId: string,
    serverMsgId?: string,
  ): { message: MessageRecord; attachment: AttachmentProjection } | null {
    if (!state.conversationId) {
      return null;
    }
    const messages = this.deps.session.getMessages(state.conversationId);
    const found = messages.find((m) =>
      serverMsgId ? m.serverMsgId === serverMsgId : m.localId === localId,
    );
    if (!found || found.revoked) {
      return null;
    }
    const attachment = extractAttachmentProjection(found);
    if (!attachment) {
      return null;
    }
    return { message: found, attachment };
  }

  private async handleLoadAttachmentMedia(
    state: ViewState,
    localId: string,
    serverMsgId: string | undefined,
    variant: "thumbnail" | "original",
  ): Promise<void> {
    const resolved = this.findMessageForAttachment(state, localId, serverMsgId);
    if (!resolved) {
      return;
    }
    const { attachment } = resolved;
    const cacheKey = `${this.deps.session.getEpoch()}::${attachment.attachmentId}::${variant}`;
    const cached = this.inlineMediaCache.get(cacheKey);
    if (cached) {
      this.postToView(state, "attachmentMedia", {
        localId,
        attachmentId: attachment.attachmentId,
        mimeType: cached.mimeType,
        dataUrl: cached.dataUrl,
      });
      return;
    }

    const originEpoch = this.deps.session.getEpoch();
    const originBinding = state.binding;
    try {
      const { bytes, mimeType: fetchedMime } =
        await this.deps.session.fetchAttachmentBytes(
          attachment.attachmentId,
          variant,
          INLINE_MEDIA_MAX_BYTES,
        );
      if (originEpoch !== this.deps.session.getEpoch() || originBinding !== state.binding) {
        return;
      }
      const preferredMime =
        (attachment.mimeType && isSafeInlineMime(attachment.mimeType)
          ? attachment.mimeType
          : "") ||
        (isSafeInlineMime(fetchedMime) ? fetchedMime : "");
      if (!preferredMime) {
        this.postToView(state, "attachmentMedia", {
          localId,
          attachmentId: attachment.attachmentId,
          mimeType: attachment.mimeType || fetchedMime || "application/octet-stream",
          error: "该格式不支持内联预览，请点击「保存」下载后查看",
        });
        return;
      }
      const cleanMime = preferredMime.split(";")[0].trim().toLowerCase();
      const dataUrl = `data:${cleanMime};base64,${Buffer.from(bytes).toString("base64")}`;
      if (this.inlineMediaCache.size >= INLINE_MEDIA_CACHE_LIMIT) {
        const oldestKey = this.inlineMediaCache.keys().next().value;
        if (oldestKey) {
          this.inlineMediaCache.delete(oldestKey);
        }
      }
      this.inlineMediaCache.set(cacheKey, { mimeType: cleanMime, dataUrl });
      this.postToView(state, "attachmentMedia", {
        localId,
        attachmentId: attachment.attachmentId,
        mimeType: cleanMime,
        dataUrl,
      });
    } catch (err) {
      if (originEpoch !== this.deps.session.getEpoch() || originBinding !== state.binding) {
        return;
      }
      this.postToView(state, "attachmentMedia", {
        localId,
        attachmentId: attachment.attachmentId,
        mimeType: attachment.mimeType || "application/octet-stream",
        error: err instanceof Error ? err.message : "加载附件失败",
      });
    }
  }

  private async handleDownloadAttachment(
    state: ViewState,
    localId: string,
    serverMsgId: string | undefined,
    requestId: string,
  ): Promise<void> {
    const resolved = this.findMessageForAttachment(state, localId, serverMsgId);
    if (!resolved) {
      this.pushError(state, "ATTACHMENT_NOT_FOUND", "未找到对应的附件记录", ["dismiss"], requestId);
      return;
    }
    const { attachment } = resolved;
    const safeName = path.basename(
      (attachment.fileName || attachment.attachmentId).replace(/[\\/]/g, "_"),
    );
    const defaultDir = os.homedir();
    const targetUri = await vscode.window.showSaveDialog({
      title: "CheeseIM: 保存附件",
      saveLabel: "保存",
      defaultUri: vscode.Uri.file(path.join(defaultDir, safeName)),
    });
    if (!targetUri) {
      return;
    }

    try {
      const { bytes } = await this.deps.session.fetchAttachmentBytes(
        attachment.attachmentId,
        "original",
      );
      await fs.writeFile(targetUri.fsPath, bytes);
      const choice = await vscode.window.showInformationMessage(
        `CheeseIM: 已保存附件至 ${targetUri.fsPath}`,
        "打开文件",
      );
      if (choice === "打开文件") {
        await vscode.commands.executeCommand("vscode.open", targetUri);
      }
    } catch (err) {
      const message = err instanceof Error ? err.message : "保存附件失败";
      this.pushError(state, "DOWNLOAD_FAILED", message, ["dismiss"], requestId);
      void vscode.window.showErrorMessage(`CheeseIM: ${message}`);
    }
  }

  private async handleSendAttachment(state: ViewState): Promise<void> {
    if (!state.conversationId) {
      return;
    }
    if (!this.deps.session.isConnected()) {
      this.pushError(state, "OFFLINE", "当前离线，无法发送附件", ["retry", "dismiss"]);
      return;
    }
    const picked = await vscode.window.showOpenDialog({
      title: "CheeseIM: 选择要发送的图片、语音、视频或文件",
      openLabel: "发送附件",
      canSelectFiles: true,
      canSelectFolders: false,
      canSelectMany: false,
    });
    if (!picked || picked.length === 0) {
      return;
    }
    try {
      await this.deps.session.sendAttachmentFile(
        state.conversationId,
        picked[0].fsPath,
      );
    } catch (err) {
      const message = err instanceof Error ? err.message : "发送附件失败";
      this.pushError(state, "SEND_ATTACHMENT_FAILED", message, ["dismiss"]);
      void vscode.window.showErrorMessage(`CheeseIM: ${message}`);
    }
  }

  dispose(): void {
    if (this.disposed) return;
    this.disposed = true;
    this.revokeReadQualification();
    for (const kind of ["conversations", "chat", "sideChat", "settings"] as const) {
      this.disposeViewSubscriptions(kind);
    }
    this.settingsGeneration++;
    this.settingsPanel?.dispose();
    this.settingsPanel = null;
    this.chatPanel?.dispose();
    this.chatPanel = null;
    this.conversationsView = null;
    this.sideChatView = null;
    this.viewStates.clear();
    this.drafts.clear();
    this.draftOwnerByConv.clear();
    for (const d of this.disposables) {
      d.dispose();
    }
    this.disposables.length = 0;
  }
}
