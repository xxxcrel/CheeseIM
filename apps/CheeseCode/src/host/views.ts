import * as crypto from "node:crypto";
import * as vscode from "vscode";
import type { ConversationRecord, MessageRecord } from "@cheeseim/sdk";
import {
  PROTOCOL_VERSION,
  parseWebviewToHostMessage,
  type ConversationProjection,
  type HostErrorAction,
  type HostToWebviewMessage,
  type MessageDeliveryState,
  type MessageProjection,
  type SessionStatusPayload,
  type SharePreviewProjection,
  type ViewKind,
  type WebviewToHostMessage,
} from "../shared/events";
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
  postMessage(message: HostToWebviewMessage): PromiseLike<boolean>;
  readonly inFlightRequests: Set<string>;
}

export interface ViewsControllerDeps {
  extensionUri: vscode.Uri;
  session: SessionService;
  projects: ProjectGroupService;
  git: GitReadOnlyAdapter;
  share: ShareService;
  outputChannel: vscode.OutputChannel;
  onManageProjectGroups: () => Promise<void>;
  onShareCommit: () => Promise<void>;
  onShareLog: () => Promise<void>;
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
  private chatPanel: vscode.WebviewPanel | null = null;

  private readonly viewStates = new Map<ViewKind, ViewState>();
  private readonly viewDisposables = new Map<ViewKind, vscode.Disposable[]>();

  private readonly drafts = new Map<string, DraftEntry>();
  private readonly draftOwnerByConv = new Map<string, ViewKind>();
  private lastKnownEpoch: number;
  private activeReadViewKind: ViewKind | null = null;
  private cachedProjectContext: ActiveProjectContext | null = null;
  private globalPreview: SharePreviewProjection | null = null;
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
      deps.session.onMessagesChange((conversationId) => {
        this.handleMessagesChanged(conversationId);
      }),
      deps.projects.onDidChangeBindings(() => {
        // Project switch isolation (§1.1 #4): refresh list pinning/grouping ONLY;
        // NEVER switch open chat views, drafts, or send targets.
        void this.refreshProjectContextAndPushList();
      }),
      vscode.window.onDidChangeWindowState((state) => {
        this.windowFocused = state.focused;
        if (!state.focused) {
          this.revokeReadQualification();
        } else {
          this.evaluateReadQualification();
        }
      }),
    );

    void this.refreshProjectContextOnly();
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
      }
    }
    this.updateBadge();
  }

  private handleSessionStateChanged(): void {
    const currentEpoch = this.deps.session.getEpoch();
    if (currentEpoch !== this.lastKnownEpoch) {
      this.lastKnownEpoch = currentEpoch;
      this.drafts.clear();
      this.draftOwnerByConv.clear();
      this.globalPreview = null;
      this.revokeReadQualification();
      for (const state of this.viewStates.values()) {
        state.binding += 1;
        state.conversationId = null;
        state.conversationTitle = "";
        state.renderedMaxSeq = 0;
        state.lastPreview = null;
        state.inFlightRequests.clear();
      }
    }

    this.updateBadge();
    for (const state of this.viewStates.values()) {
      this.pushSessionStatus(state);
      if (state.viewKind === "conversations") {
        this.pushConversations(state);
      } else if (state.conversationId) {
        this.pushDraftState(state, state.conversationId, false);
      }
    }
    this.evaluateReadQualification();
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

  private buildSessionStatus(): SessionStatusPayload {
    const snap = this.deps.session.getSnapshot();
    const binding = this.cachedProjectContext?.binding ?? null;
    return {
      phase: snap.phase,
      userId: snap.userId,
      displayName: snap.displayName,
      apiBaseUrl: snap.endpoints?.apiBaseUrl,
      wsUrl: snap.endpoints?.wsUrl,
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
      return {
        localId: m.localId,
        serverMsgId: m.serverMsgId || undefined,
        clientMsgId: m.clientMsgId || undefined,
        conversationId: m.conversationId,
        senderId: m.senderId,
        senderName: m.senderName || m.senderId,
        seq: Math.max(0, Math.floor(m.seq || 0)),
        sendTime: Math.max(0, Math.floor(m.sendTime || 0)),
        text: m.revoked ? "" : m.text || "",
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
    this.postToView(state, "sessionStatus", this.buildSessionStatus());
  }

  private pushConversations(state: ViewState): void {
    this.postToView(state, "conversations", {
      items: this.projectConversations(),
      loading:
        this.deps.session.getSnapshot().phase === "connecting" ||
        this.deps.session.getSnapshot().phase === "authenticating",
    });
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
      this.pushSessionStatus(state);
      if (viewKind === "conversations") {
        this.pushConversations(state);
      } else {
        this.hydrateChatView(state);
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
          await this.deps.session.sendText(convId, textToSend);
        } catch (err) {
          // Restore draft ONLY if the user hasn't typed newer text since send started.
          if (entry.version === consumedVersion && entry.text === "") {
            entry.version += 1;
            entry.text = textToSend;
            this.pushDraftState(state, convId, false);
          }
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

      case "uiAction": {
        await this.handleUiAction(msg.payload.action, state);
        return;
      }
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
        this.pushSessionStatus(state);
        this.pushConversations(state);
        return;
      case "shareCommit":
        await this.deps.onShareCommit();
        return;
      case "shareLog":
        await this.deps.onShareLog();
        return;
      case "clearFilters":
        return;
    }
  }

  dispose(): void {
    if (this.disposed) return;
    this.disposed = true;
    this.revokeReadQualification();
    for (const kind of ["conversations", "chat", "sideChat"] as const) {
      this.disposeViewSubscriptions(kind);
    }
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
