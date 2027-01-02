import {
  PROTOCOL_VERSION,
  parseHostToWebviewMessage,
  type AttachmentMediaVariant,
  type ConversationActionKind,
  type DensityMode,
  type FriendRequestActionKind,
  type GroupMemberActionKind,
  type HostToWebviewMessage,
  type ReplyToPayload,
  type SendKeyMode,
  type UiActionKind,
  type ViewKind,
  type WebviewToHostMessage,
} from "../shared/events";

interface VsCodeApiLike {
  postMessage(message: unknown): void;
}

declare global {
  interface Window {
    acquireVsCodeApi?: () => VsCodeApiLike;
  }
}

export type HostMessageListener = (message: HostToWebviewMessage) => void;

const fallbackApi: VsCodeApiLike = {
  postMessage() {
    // Graceful no-op fallback when running outside VS Code Webview (e.g. unit tests).
  },
};

function acquireApi(): VsCodeApiLike {
  if (typeof window !== "undefined" && typeof window.acquireVsCodeApi === "function") {
    return window.acquireVsCodeApi();
  }
  return fallbackApi;
}

export class WebviewBridge {
  private readonly api: VsCodeApiLike;
  private epoch = 0;
  private binding = 0;
  private lastRevision = -1;
  private requestCounter = 0;
  private readonly listeners = new Set<HostMessageListener>();
  private messageHandler: ((event: MessageEvent) => void) | null = null;

  constructor(api?: VsCodeApiLike) {
    this.api = api ?? acquireApi();
  }

  public getEpoch(): number {
    return this.epoch;
  }

  public getBinding(): number {
    return this.binding;
  }

  public getLastRevision(): number {
    return this.lastRevision < 0 ? 0 : this.lastRevision;
  }

  public nextRequestId(): string {
    this.requestCounter += 1;
    return `req-${this.requestCounter}`;
  }

  public startListening(): () => void {
    if (typeof window === "undefined") {
      return () => undefined;
    }
    if (!this.messageHandler) {
      this.messageHandler = (event: MessageEvent) => {
        this.handleRawMessage(event.data);
      };
      window.addEventListener("message", this.messageHandler);
    }
    return () => {
      if (this.messageHandler && typeof window !== "undefined") {
        window.removeEventListener("message", this.messageHandler);
        this.messageHandler = null;
      }
    };
  }

  public subscribe(listener: HostMessageListener): () => void {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  }

  public handleRawMessage(raw: unknown): HostToWebviewMessage | null {
    const parsed = parseHostToWebviewMessage(raw);
    if (!parsed.ok) {
      return null;
    }
    const msg = parsed.value;

    // Drop stale epoch or stale binding messages.
    if (msg.epoch < this.epoch) {
      return null;
    }
    if (msg.epoch === this.epoch && msg.binding < this.binding) {
      return null;
    }

    if (msg.epoch > this.epoch || msg.binding > this.binding) {
      this.epoch = msg.epoch;
      this.binding = msg.binding;
      this.lastRevision = msg.revision;
    } else {
      // Same epoch & binding: drop strictly stale revisions.
      if (msg.revision < this.lastRevision) {
        return null;
      }
      this.lastRevision = msg.revision;
    }

    for (const listener of this.listeners) {
      listener(msg);
    }
    return msg;
  }

  private post<T extends WebviewToHostMessage>(
    type: T["type"],
    payload: T["payload"],
  ): void {
    const message = {
      v: PROTOCOL_VERSION,
      type,
      requestId: this.nextRequestId(),
      epoch: this.epoch,
      binding: this.binding,
      payload,
    } as WebviewToHostMessage;
    this.api.postMessage(message);
  }

  public ready(viewKind: ViewKind): void {
    this.post("ready", {
      viewKind,
      supportedVersion: PROTOCOL_VERSION,
    });
  }

  public open(conversationId: string): void {
    this.post("open", { conversationId });
  }

  public openDirect(targetUserId: string, title?: string): void {
    const payload: { targetUserId: string; title?: string } = { targetUserId };
    if (title !== undefined) {
      payload.title = title;
    }
    this.post("openDirect", payload);
  }

  public openGroup(groupId: string, groupName?: string): void {
    const payload: { groupId: string; groupName?: string } = { groupId };
    if (groupName !== undefined) {
      payload.groupName = groupName;
    }
    this.post("openGroup", payload);
  }

  public friendRequestAction(
    action: FriendRequestActionKind,
    friendUserId: string,
  ): void {
    this.post("friendRequestAction", { action, friendUserId });
  }

  public older(earliestSeq: number): void {
    this.post("older", { earliestSeq });
  }

  public draft(draftVersion: number, text: string): void {
    this.post("draft", { draftVersion, text });
  }

  public sendText(draftVersion: number, replyTo?: ReplyToPayload): void {
    const payload: { draftVersion: number; replyTo?: ReplyToPayload } = {
      draftVersion,
    };
    if (replyTo) {
      payload.replyTo = replyTo;
    }
    this.post("sendText", payload);
  }

  public copyText(text: string): void {
    this.post("copyText", { text });
  }

  public revokeMessage(conversationId: string, serverMsgId: string): void {
    this.post("revokeMessage", { conversationId, serverMsgId });
  }

  public loadSettingsState(): void {
    this.post("loadSettingsState", {});
  }

  public updateProfile(patch: { nickname?: string }): void {
    const payload: { nickname?: string } = {};
    if (patch.nickname !== undefined) {
      payload.nickname = patch.nickname;
    }
    this.post("updateProfile", payload);
  }

  public updateSettings(patch: {
    sendKey?: SendKeyMode;
    density?: DensityMode;
    receiveOpt?: 0 | 1 | 2;
  }): void {
    const payload: {
      sendKey?: SendKeyMode;
      density?: DensityMode;
      receiveOpt?: 0 | 1 | 2;
    } = {};
    if (patch.sendKey !== undefined) payload.sendKey = patch.sendKey;
    if (patch.density !== undefined) payload.density = patch.density;
    if (patch.receiveOpt !== undefined) payload.receiveOpt = patch.receiveOpt;
    this.post("updateSettings", payload);
  }

  public deviceAction(
    action: "refresh" | "kickoff" | "kickoffAll",
    deviceId?: string,
  ): void {
    const payload: {
      action: "refresh" | "kickoff" | "kickoffAll";
      deviceId?: string;
    } = { action };
    if (deviceId !== undefined) payload.deviceId = deviceId;
    this.post("deviceAction", payload);
  }

  public openExternalLink(url: string): void {
    this.post("openExternalLink", { url });
  }

  public openFileLink(target: {
    path: string;
    line?: number;
    endLine?: number;
  }): void {
    const payload: { path: string; line?: number; endLine?: number } = {
      path: target.path,
    };
    if (target.line !== undefined) payload.line = target.line;
    if (target.endLine !== undefined) payload.endLine = target.endLine;
    this.post("openFileLink", payload);
  }

  public reviewAgentChanges(paths: string[]): void {
    this.post("reviewAgentChanges", { paths });
  }

  public updateAgentThread(patch: {
    conversationId: string;
    activeAgentId?: string;
    permissionMode?: "plan" | "ask" | "auto";
    useWorktree?: boolean;
  }): void {
    this.post("updateAgentThread", patch);
  }

  public resetAgentThread(conversationId: string): void {
    this.post("resetAgentThread", { conversationId });
  }

  public resolveAgentPermission(
    nonce: string,
    decision: "once" | "session" | "deny",
  ): void {
    this.post("resolveAgentPermission", { nonce, decision });
  }

  public threadWorktreeAction(params: {
    conversationId: string;
    action: "commit" | "merge" | "cleanup" | "diff";
    message?: string;
    force?: boolean;
  }): void {
    this.post("threadWorktreeAction", params);
  }

  public manageTrustedBot(action: "add" | "remove", botUserId: string): void {
    this.post("manageTrustedBot", { action, botUserId });
  }

  public executeAgentCommand(command: string, replyToMsgId?: string): void {
    const payload: { command: string; replyToMsgId?: string } = { command };
    if (replyToMsgId) payload.replyToMsgId = replyToMsgId;
    this.post("agentCommand", payload);
  }

  public retry(clientMsgId: string): void {
    this.post("retry", { clientMsgId });
  }

  public focus(focused: boolean): void {
    this.post("focus", { focused });
  }

  public atBottom(
    atBottom: boolean,
    renderedMaxSeq: number,
    revision: number,
  ): void {
    this.post("atBottom", { atBottom, renderedMaxSeq, revision });
  }

  public cancelPreview(previewId: string): void {
    this.post("cancelPreview", { previewId });
  }

  public locate(ref: { serverMsgId?: string; localId: string }): void {
    const payload: { serverMsgId?: string; localId: string } = {
      localId: ref.localId,
    };
    if (ref.serverMsgId !== undefined) {
      payload.serverMsgId = ref.serverMsgId;
    }
    this.post("locate", payload);
  }

  public loadAttachmentMedia(ref: {
    localId: string;
    serverMsgId?: string;
    variant?: AttachmentMediaVariant;
  }): void {
    const payload: {
      localId: string;
      serverMsgId?: string;
      variant?: AttachmentMediaVariant;
    } = { localId: ref.localId };
    if (ref.serverMsgId !== undefined) {
      payload.serverMsgId = ref.serverMsgId;
    }
    if (ref.variant !== undefined) {
      payload.variant = ref.variant;
    }
    this.post("loadAttachmentMedia", payload);
  }

  public downloadAttachment(ref: { localId: string; serverMsgId?: string }): void {
    const payload: { localId: string; serverMsgId?: string } = {
      localId: ref.localId,
    };
    if (ref.serverMsgId !== undefined) {
      payload.serverMsgId = ref.serverMsgId;
    }
    this.post("downloadAttachment", payload);
  }

  public uiAction(action: UiActionKind): void {
    this.post("uiAction", { action });
  }

  public logPreviewEdit(previewId: string, editedText: string): void {
    this.post("logPreviewEdit", { previewId, editedText });
  }

  public loadConversationDetail(): void {
    this.post("loadConversationDetail", {});
  }

  public updateConversationPref(patch: {
    pinned?: boolean;
    recvMsgOpt?: 0 | 1 | 2;
  }): void {
    const payload: { pinned?: boolean; recvMsgOpt?: 0 | 1 | 2 } = {};
    if (patch.pinned !== undefined) {
      payload.pinned = patch.pinned;
    }
    if (patch.recvMsgOpt !== undefined) {
      payload.recvMsgOpt = patch.recvMsgOpt;
    }
    this.post("updateConversationPref", payload);
  }

  public conversationAction(action: ConversationActionKind): void {
    this.post("conversationAction", { action });
  }

  public groupMemberAction(action: GroupMemberActionKind, userId: string): void {
    this.post("groupMemberAction", { action, userId });
  }
}

export const vscodeBridge = new WebviewBridge();
