import {
  PROTOCOL_VERSION,
  parseHostToWebviewMessage,
  type HostToWebviewMessage,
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

  public older(earliestSeq: number): void {
    this.post("older", { earliestSeq });
  }

  public draft(draftVersion: number, text: string): void {
    this.post("draft", { draftVersion, text });
  }

  public sendText(draftVersion: number): void {
    this.post("sendText", { draftVersion });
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

  public uiAction(action: UiActionKind): void {
    this.post("uiAction", { action });
  }

  public logPreviewEdit(previewId: string, editedText: string): void {
    this.post("logPreviewEdit", { previewId, editedText });
  }
}

export const vscodeBridge = new WebviewBridge();
